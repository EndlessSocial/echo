package social.endless.echo.mobile.core

import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encrypted direct messages, compatible with the web client: X3DH, a double ratchet over P-256, and
 * device bindings signed by the account key. A port of src/services/signalProtocol.ts,
 * dmIdentity.ts, dmSessionEpoch.ts and dmReceiveState.ts. Interoperability is tested against that
 * code itself, see tools/dm-peer.mjs.
 */

/** Why a message was not accepted. Only [Retry] is worth trying again. */
internal sealed class ChatException(message: String) : GeneralSecurityException(message)
internal class RejectedMessage(message: String) : ChatException(message)
internal class DuplicateMessage : ChatException("Already accepted")
internal class RetryMessage(message: String) : ChatException(message)
/** The other person's messaging identity is not the one this phone knows. */
internal class ChangedIdentity(message: String) : ChatException(message)

private val encoder = Base64.getEncoder()

internal fun ByteArray.base64(): String = encoder.encodeToString(this)

internal fun canonicalBase64(text: String): ByteArray {
    val bytes = try {
        Base64.getDecoder().decode(text)
    } catch (_: IllegalArgumentException) {
        throw RejectedMessage("Invalid encoding")
    }
    if (bytes.base64() != text) throw RejectedMessage("Invalid encoding")
    return bytes
}

/** NIST P-256 with the raw encodings browsers use. */
internal object P256 {
    // Taken from a key, because Android 7 has no AlgorithmParameters for curves.
    private val parameters: ECParameterSpec = KeyPairGenerator.getInstance("EC").run {
        initialize(ECGenParameterSpec("secp256r1"))
        (generateKeyPair().public as ECPublicKey).params
    }
    private val prime = BigInteger("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff", 16)

    class Pair(val public: String, val private: String)

    private fun fixed(value: BigInteger, size: Int = 32): ByteArray {
        val bytes = value.toByteArray()
        return ByteArray(size).also { out ->
            val from = maxOf(0, bytes.size - size)
            bytes.copyInto(out, size - (bytes.size - from), from)
        }
    }

    fun generate(): Pair {
        val keys = KeyPairGenerator.getInstance("EC").run {
            initialize(ECGenParameterSpec("secp256r1"), secureRandom)
            generateKeyPair()
        }
        val point = (keys.public as ECPublicKey).w
        return Pair((byteArrayOf(4) + fixed(point.affineX) + fixed(point.affineY)).base64(), keys.private.encoded.base64())
    }

    fun public(text: String): ECPublicKey {
        val raw = canonicalBase64(text)
        if (raw.size != 65 || raw[0].toInt() != 4) throw RejectedMessage("Invalid key")
        val x = BigInteger(1, raw.copyOfRange(1, 33))
        val y = BigInteger(1, raw.copyOfRange(33, 65))
        // Not every Android version checks this, and a point off the curve would leak key bits.
        val right = x.pow(3).add(parameters.curve.a.multiply(x)).add(parameters.curve.b)
        if (x >= prime || y >= prime || y.pow(2).subtract(right).mod(prime) != BigInteger.ZERO) throw RejectedMessage("Invalid key")
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), parameters)) as ECPublicKey
    }

    private fun private(text: String): PrivateKey =
        KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(text)))

    fun agree(private: String, public: String): ByteArray = KeyAgreement.getInstance("ECDH").run {
        init(private(private))
        doPhase(public(public), true)
        generateSecret()
    }

    fun sign(private: String, data: ByteArray): String {
        val der = Signature.getInstance("SHA256withECDSA").run {
            initSign(private(private), secureRandom)
            update(data)
            sign()
        }
        // SEQUENCE { INTEGER r, INTEGER s } to r || s
        var at = 2
        fun integer(): ByteArray {
            val length = der[at + 1].toInt()
            return fixed(BigInteger(1, der.copyOfRange(at + 2, at + 2 + length))).also { at += 2 + length }
        }
        return (integer() + integer()).base64()
    }

    fun verify(public: String, data: ByteArray, signature: String): Boolean {
        val raw = canonicalBase64(signature)
        if (raw.size != 64) return false
        fun integer(bytes: ByteArray): ByteArray = BigInteger(1, bytes).toByteArray().let { byteArrayOf(2, it.size.toByte()) + it }
        val body = integer(raw.copyOfRange(0, 32)) + integer(raw.copyOfRange(32, 64))
        return try {
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(public(public))
                update(data)
                verify(byteArrayOf(0x30, body.size.toByte()) + body)
            }
        } catch (_: java.security.SignatureException) {
            false
        }
    }
}

private fun hmac(key: ByteArray, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
    init(SecretKeySpec(key, "HmacSHA256"))
    doFinal(data)
}

internal fun hkdf(input: ByteArray, salt: ByteArray?, info: String, length: Int): ByteArray {
    val seed = hmac(salt ?: ByteArray(32), input)
    var block = ByteArray(0)
    var out = ByteArray(0)
    var counter = 1
    while (out.size < length) {
        block = hmac(seed, block + info.toByteArray() + byteArrayOf(counter++.toByte()))
        out += block
    }
    return out.copyOf(length)
}

private fun aead(mode: Int, messageKey: String, data: ByteArray, aad: String): ByteArray {
    val derived = hkdf(messageKey.unhex(), null, "WhisperMessageKeys", 80)
    return Cipher.getInstance("AES/GCM/NoPadding").run {
        init(mode, SecretKeySpec(derived, 0, 32, "AES"), GCMParameterSpec(128, derived, 32, 12))
        updateAAD(aad.toByteArray(Charsets.UTF_8))
        if (mode == Cipher.ENCRYPT_MODE) derived.copyOfRange(32, 44) + doFinal(data) else doFinal(data, 12, data.size - 12)
    }
}

internal data class Envelope(
    val auth: String, val epoch: String, val eph: String?, val opkId: String?,
    val dh: String, val n: Long, val pn: Long, val ct: String,
) {
    fun toFields(): Map<String, Any?> = linkedMapOf(
        "v" to 5L, "auth" to auth, "epoch" to epoch, "eph" to (eph ?: Js.Undefined), "opkId" to (opkId ?: Js.Undefined),
        "dh" to dh, "n" to n, "pn" to pn, "ct" to ct,
    )

    fun fingerprint(sender: String, recipient: String): String = sha256Hex(Js.stringify(
        listOf("interpoll/dm/receive", 1, sender, recipient, 5, auth, epoch, dh, n, pn, eph, opkId, ct)))

    /** What a delivery receipt confirms: dmDelivery.ts. */
    fun digest(id: String, sender: String, recipient: String): String = sha256Hex(Js.stringify(
        listOf("interpoll-dm-delivery-1", id, sender, recipient, 5, eph ?: "", opkId ?: "", dh, n, pn, ct, auth, epoch)))

    fun aad(senderIdentity: String): String = Js.stringify(
        listOf("interpoll/dm/message", 5, senderIdentity, dh, n, pn, eph, opkId, auth, epoch))

    companion object {
        private const val MAX_SIZE = 256 * 1024

        fun read(fields: Map<String, Any?>): Envelope {
            fun count(key: String): Long = (fields[key] as? Long)?.takeIf { it in 0..9_007_199_254_740_991 } ?: throw RejectedMessage("Malformed message")
            fun required(key: String): String = fields[key] as? String ?: throw RejectedMessage("Malformed message")
            if (fields["v"] != 5L) throw RejectedMessage("Unsupported message version")
            val envelope = Envelope(required("auth"), required("epoch"), fields["eph"] as? String, fields["opkId"] as? String,
                required("dh"), count("n"), count("pn"), required("ct"))
            if (envelope.auth.length + envelope.epoch.length + envelope.ct.length > MAX_SIZE) throw RejectedMessage("Message is too large")
            if (canonicalBase64(envelope.dh).size != 65 || envelope.eph?.let { canonicalBase64(it).size != 65 } == true ||
                canonicalBase64(envelope.ct).size < 28) throw RejectedMessage("Malformed message")
            return envelope
        }
    }
}

private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
private fun Any?.positive(): Long = (this as? Long)?.takeIf { it > 0 } ?: throw RejectedMessage("Invalid number")

/** A messaging identity and its prekeys, proven to belong to an account. */
internal class Bundle private constructor(val fields: Map<String, Any?>) {
    val binding = fields.obj("binding").orEmpty()
    val account get() = binding.text("accountId")
    val identity get() = fields.text("ik")
    val signingKey get() = fields.text("ikSignPub")
    val prekey get() = fields.text("spk")
    val prekeyId get() = fields.text("spkId")
    val prekeyGeneration get() = fields.long("spkGeneration")
    val oneTimeKey get() = fields["opk"] as? String
    val oneTimeKeyId get() = fields["opkId"] as? String

    /** The bundle as it enters the signed transcript of a conversation. */
    fun transcript(withOneTimeKey: Boolean): Map<String, Any?> {
        val selected = if (withOneTimeKey) fields.obj("selectedOPK") else null
        return LinkedHashMap(fields).apply {
            put("opks", listOfNotNull(selected))
            put("selectedOPK", selected)
            remove("opk")
            remove("opkId")
            if (selected != null) {
                put("opk", selected["pub"])
                put("opkId", selected["id"])
            }
        }
    }

    companion object {
        fun bindingText(b: Map<String, Any?>): String = Js.stringify(listOf("interpoll/dm/device-binding", 1, b["accountId"],
            b["deviceId"], b["generation"], b["ik"], b["ikSignPub"], "dm-auth-v1"))

        fun prekeyText(f: Map<String, Any?>): String = f.obj("binding").orEmpty().let { b ->
            Js.stringify(listOf("interpoll/dm/spk", 1, b["accountId"], b["deviceId"], b["generation"], f["ik"], f["ikSignPub"],
                f["spkId"], f["spkGeneration"], f["spk"]))
        }

        fun oneTimeKeyText(f: Map<String, Any?>, id: Any?, public: Any?): String = f.obj("binding").orEmpty().let { b ->
            Js.stringify(listOf("interpoll/dm/opk", 1, b["accountId"], b["deviceId"], b["generation"], f["ik"], f["spkId"],
                f["spkGeneration"], id, public))
        }

        /** Checks every signature down from the account key. */
        fun verify(fields: Map<String, Any?>, account: String): Bundle {
            val bundle = Bundle(fields)
            val b = bundle.binding
            fun check(condition: Boolean, problem: String) { if (!condition) throw RejectedMessage(problem) }
            check(fields["version"] == 1L && b["version"] == 1L, "Authenticated identity required")
            check(isAccountId(account) && b["accountId"] == account && uuid.matches(b.text("deviceId")) &&
                b["capabilities"] == "dm-auth-v1", "Invalid identity")
            b["generation"].positive()
            P256.public(b.text("ik"))
            check(verifyText(bindingText(b), b.text("signature"), account), "The account did not authorize this identity")
            check(fields["ik"] == b["ik"] && fields["ikSignPub"] == b["ikSignPub"] && uuid.matches(bundle.prekeyId), "Prekey mismatch")
            fields["spkGeneration"].positive()
            P256.public(bundle.prekey)
            check(P256.verify(bundle.signingKey, prekeyText(fields).toByteArray(), fields.text("spkAuthorization")), "Unauthorized prekey")
            val keys = fields["opks"] as? List<*> ?: throw RejectedMessage("Invalid one-time keys")
            check(keys.size <= 1000 && "selectedOPK" in fields, "Invalid one-time keys")
            val ids = HashSet<String>()
            keys.forEach { entry ->
                val key = entry.asFields() ?: throw RejectedMessage("Invalid one-time key")
                check(uuid.matches(key.text("id")) && ids.add(key.text("id")), "Invalid one-time key")
                P256.public(key.text("pub"))
                check(P256.verify(bundle.signingKey, oneTimeKeyText(fields, key["id"], key["pub"]).toByteArray(), key.text("signature")),
                    "Unauthorized one-time key")
            }
            val selected = fields.obj("selectedOPK")
            if (selected != null) {
                val listed = keys.firstOrNull { it.asFields()?.get("id") == selected["id"] }.asFields()
                check(listed != null && listed["pub"] == selected["pub"] && listed["signature"] == selected["signature"] &&
                    fields["opkId"] == selected["id"] && fields["opk"] == selected["pub"], "One-time key mismatch")
            } else check(bundle.oneTimeKey == null && bundle.oneTimeKeyId == null, "One-time key mismatch")
            return bundle
        }
    }
}

/** One handshake, as proposed by its initiator. Conversations are a chain of these. */
private class Epoch(val id: String, val generation: Long, val parent: String?, val initiator: String, val certificate: String) {
    fun toFields() = mapOf("id" to id, "generation" to generation, "parent" to parent, "initiator" to initiator, "certificate" to certificate)

    companion object {
        fun from(f: Map<String, Any?>) = Epoch(f.text("id"), f.long("generation"), f["parent"] as? String, f.text("initiator"), f.text("certificate"))

        fun create(signingKey: String, auth: String, eph: String, dh: String, generation: Long, parent: String?): String {
            val payload = listOf("interpoll/dm/epoch", 1, generation, parent, auth, eph, dh)
            return Js.stringify(payload + P256.sign(signingKey, Js.stringify(payload).toByteArray()))
        }

        fun verify(certificate: String, auth: String): Epoch {
            val p = parse(certificate)
            fun check(condition: Boolean) { if (!condition) throw RejectedMessage("Invalid session certificate") }
            check(p.size == 8 && p[0] == "interpoll/dm/epoch" && p[1] == 1L && Js.stringify(p) == certificate && p[4] == auth)
            val generation = p[2].positive()
            check(if (generation == 1L) p[3] == null else isAccountId(p[3] as? String ?: ""))
            check(p[5] is String && p[6] is String && p[7] is String)
            val sender = parse(auth).getOrNull(2).asFields() ?: throw RejectedMessage("Invalid session certificate")
            val payload = Js.stringify(p.take(7))
            check(P256.verify(sender.text("ikSignPub"), payload.toByteArray(), p[7] as String))
            return Epoch(sha256Hex(payload), generation, p[3] as? String, sender.obj("binding").orEmpty().text("accountId"), certificate)
        }

        fun header(certificate: String): Pair<Any?, Any?> = parse(certificate).let { it[5] to it[6] }
    }
}

private fun parse(text: String): List<Any?> = try {
    Js.parse(text) as? List<Any?>
} catch (_: Js.ParseException) {
    null
} ?: throw RejectedMessage("Malformed handshake")

/** Sending and receiving chains. Immutable: a failed message must leave no trace. */
private data class Ratchet(
    val sendPublic: String, val sendPrivate: String, val theirs: String, val root: String,
    val sendChain: String, val receiveChain: String, val sent: Long, val received: Long, val previous: Long,
    val auth: String, val epoch: String,
    /** "key:number" to message key and the ratchet turn it was kept in. */
    val skipped: Map<String, Pair<String, Long>> = emptyMap(),
    val closed: List<String> = emptyList(), val turn: Long = 0,
) {
    fun toFields(): Map<String, Any?> = mapOf(
        "sendPublic" to sendPublic, "sendPrivate" to sendPrivate, "theirs" to theirs, "root" to root, "sendChain" to sendChain,
        "receiveChain" to receiveChain, "sent" to sent, "received" to received, "previous" to previous, "auth" to auth,
        "epoch" to epoch, "skipped" to skipped.mapValues { listOf(it.value.first, it.value.second) }, "closed" to closed, "turn" to turn,
    )

    private fun tidy(): Ratchet {
        val recent = skipped.filterValues { turn - it.second <= MAX_SKIPPED_TURNS }
        return copy(skipped = recent.entries.drop(maxOf(0, recent.size - MAX_SKIP)).associate { it.key to it.value })
    }

    private fun skipTo(until: Long): Ratchet {
        if (until > received + MAX_SKIP) throw RejectedMessage("Too many missing messages")
        var chain = receiveChain
        val kept = LinkedHashMap(skipped)
        for (number in received until until) {
            val (next, key) = chainStep(chain)
            kept["$theirs:$number"] = key to turn
            chain = next
        }
        return copy(receiveChain = chain, received = maxOf(received, until), skipped = kept).tidy()
    }

    fun encrypt(text: String, identity: String, eph: String?, opkId: String?): Pair<Envelope, Ratchet> {
        var state = this
        if (sendChain.isEmpty()) {
            // First answer in a conversation the other side started.
            val fresh = P256.generate()
            val (root, chain) = rootStep(root, P256.agree(fresh.private, theirs))
            state = copy(sendPublic = fresh.public, sendPrivate = fresh.private, root = root, sendChain = chain, sent = 0, previous = sent)
        }
        val (chain, key) = chainStep(state.sendChain)
        val draft = Envelope(auth, epoch, eph, opkId, state.sendPublic, state.sent, state.previous, "")
        val sealed = aead(Cipher.ENCRYPT_MODE, key, text.toByteArray(Charsets.UTF_8), draft.aad(identity)).base64()
        return draft.copy(ct = sealed) to state.copy(sendChain = chain, sent = state.sent + 1)
    }

    fun decrypt(envelope: Envelope, senderIdentity: String): Pair<String, Ratchet> {
        val slot = envelope.dh + ":" + envelope.n
        skipped[slot]?.let { (key, _) -> return open(key, envelope, senderIdentity) to copy(skipped = skipped - slot) }
        if ((envelope.dh == theirs && envelope.n < received) || envelope.dh in closed) throw RejectedMessage("Message was already used")
        // Whoever wrote first has no receiving chain until the answer brings a new key. The old key cannot start one.
        if (envelope.dh == theirs && receiveChain.isEmpty()) throw RejectedMessage("Unexpected ratchet key")
        var state = tidy()
        if (envelope.dh != theirs) {
            if (state.receiveChain.isNotEmpty()) state = state.skipTo(envelope.pn)
            val (root1, receiving) = rootStep(state.root, P256.agree(state.sendPrivate, envelope.dh))
            val fresh = P256.generate()
            val (root2, sending) = rootStep(root1, P256.agree(fresh.private, envelope.dh))
            state = state.copy(sendPublic = fresh.public, sendPrivate = fresh.private, theirs = envelope.dh, root = root2,
                sendChain = sending, receiveChain = receiving, sent = 0, received = 0, previous = state.sent,
                closed = (state.closed + state.theirs).filter(String::isNotEmpty).takeLast(MAX_CLOSED), turn = state.turn + 1).tidy()
        }
        state = state.skipTo(envelope.n)
        val (chain, key) = chainStep(state.receiveChain)
        return open(key, envelope, senderIdentity) to state.copy(receiveChain = chain, received = state.received + 1)
    }

    private fun open(key: String, envelope: Envelope, senderIdentity: String): String = try {
        String(aead(Cipher.DECRYPT_MODE, key, canonicalBase64(envelope.ct), envelope.aad(senderIdentity)), Charsets.UTF_8)
    } catch (_: javax.crypto.BadPaddingException) {
        throw RejectedMessage("The message was changed on its way")
    }

    companion object {
        private const val MAX_SKIP = 1000
        private const val MAX_SKIPPED_TURNS = 4
        private const val MAX_CLOSED = 64

        private fun chainStep(chain: String): Pair<String, String> {
            val key = chain.unhex()
            return hmac(key, byteArrayOf(2)).hex() to hmac(key, byteArrayOf(1)).hex()
        }

        fun rootStep(root: String, secret: ByteArray): Pair<String, String> {
            val out = hkdf(secret, root.unhex(), "WhisperRatchet", 64)
            return out.copyOf(32).hex() to out.copyOfRange(32, 64).hex()
        }

        fun from(f: Map<String, Any?>): Ratchet = Ratchet(
            f.text("sendPublic"), f.text("sendPrivate"), f.text("theirs"), f.text("root"), f.text("sendChain"), f.text("receiveChain"),
            f.long("sent"), f.long("received"), f.long("previous"), f.text("auth"), f.text("epoch"),
            f.obj("skipped").orEmpty().mapValues { (_, value) -> (value as List<*>).let { it[0] as String to it[1] as Long } },
            (f["closed"] as? List<*>).orEmpty().filterIsInstance<String>(), f.long("turn"),
        )
    }
}

/** What this phone keeps about its own messaging identity. */
internal class OwnIdentity(private val store: Store, private val account: AccountKey) {
    interface Store {
        fun read(name: String): Map<String, Any?>?
        fun write(name: String, value: Map<String, Any?>)
    }

    private var state: Map<String, Any?> = store.read("identity") ?: create()
    val identityPrivate get() = state.obj("ik").orEmpty().text("private")
    val prekeyPrivate get() = state.obj("spk").orEmpty().text("private")
    val signingPrivate get() = state.obj("sign").orEmpty().text("private")
    val deviceId get() = state.obj("binding").orEmpty().text("deviceId")
    var bundle: Bundle = publish()
        private set

    private fun pool(): List<Map<String, Any?>> = (state["pool"] as? List<*>).orEmpty().mapNotNull { it.asFields() }

    private fun create(): Map<String, Any?> {
        fun pair() = P256.generate().let { mapOf("public" to it.public, "private" to it.private) }
        val identity = pair()
        val signing = pair()
        val binding = linkedMapOf<String, Any?>("version" to 1L, "accountId" to account.publicKey, "deviceId" to UUID.randomUUID().toString(),
            "generation" to 1L, "ik" to identity["public"], "ikSignPub" to signing["public"], "capabilities" to "dm-auth-v1")
        binding["signature"] = account.sign(Bundle.bindingText(binding))
        return mapOf("ik" to identity, "sign" to signing, "spk" to pair(), "spkId" to UUID.randomUUID().toString(), "binding" to binding,
            "pool" to newKeys(POOL_SIZE)).also { store.write("identity", it) }
    }

    private fun newKeys(count: Int): List<Map<String, Any?>> = List(count) {
        P256.generate().let { mapOf("id" to UUID.randomUUID().toString(), "public" to it.public, "private" to it.private) }
    }

    private fun publish(): Bundle {
        val sign = signingPrivate
        val prekey = state.obj("spk").orEmpty().text("public")
        val fields = linkedMapOf<String, Any?>(
            "ik" to state.obj("ik").orEmpty()["public"], "ikSignPub" to state.obj("sign").orEmpty()["public"], "spk" to prekey,
            "spkSig" to P256.sign(sign, canonicalBase64(prekey)), "version" to 1L, "binding" to state["binding"],
            "spkId" to state["spkId"], "spkGeneration" to 1L,
        )
        fields["spkAuthorization"] = P256.sign(sign, Bundle.prekeyText(fields).toByteArray())
        val keys = pool().map { entry ->
            mapOf("id" to entry["id"], "pub" to entry["public"],
                "signature" to P256.sign(sign, Bundle.oneTimeKeyText(fields, entry["id"], entry["public"]).toByteArray()))
        }
        fields["opks"] = keys
        fields["selectedOPK"] = keys.firstOrNull()
        keys.firstOrNull()?.let {
            fields["opkId"] = it["id"]
            fields["opk"] = it["pub"]
        }
        return Bundle.verify(fields, account.publicKey)
    }

    fun oneTimeKey(id: String): String? = pool().firstOrNull { it["id"] == id }?.text("private")

    /** Forgets a one-time key after use, and publishes new ones when few are left. Returns true when the bundle changed. */
    fun consume(id: String): Boolean {
        val rest = pool().filterNot { it["id"] == id }
        state = state + ("pool" to if (rest.size <= LOW_WATER) rest + newKeys(POOL_SIZE - rest.size) else rest)
        store.write("identity", state)
        bundle = publish()
        return true
    }

    private companion object {
        const val POOL_SIZE = 20
        const val LOW_WATER = 5
    }
}

/**
 * The encrypted side of one conversation. Changes are collected in [state] and only become real when
 * the caller stores them, together with the message they belong to.
 */
internal class Conversation(private val own: OwnIdentity, private val me: String, private val them: String, var state: Map<String, Any?>) {
    private val epochs get() = state.obj("epochs")

    /** The identity this phone first saw for the other person, which must not change silently. */
    private fun continuity(bundle: Bundle): Map<String, Any?> {
        val known = state.obj("trust")
        if (known != null) {
            val before = known.obj("binding").orEmpty()
            if (Bundle.bindingText(before) != Bundle.bindingText(bundle.binding)) {
                throw ChangedIdentity("This person uses a new phone or browser for messages.")
            }
            val generation = known.long("spkGeneration")
            val samePrekey = bundle.prekeyId == known["spkId"] && bundle.prekey == known["spk"]
            if (bundle.prekeyGeneration < generation || (bundle.prekeyGeneration == generation) != samePrekey) {
                throw RejectedMessage("An outdated key was replayed")
            }
        }
        return mapOf("binding" to bundle.binding, "spkId" to bundle.prekeyId, "spkGeneration" to bundle.prekeyGeneration, "spk" to bundle.prekey)
    }

    val theirSigningKey: String? get() = state.obj("trust")?.obj("binding")?.text("ikSignPub")
    val needsBundle: Boolean get() = state.obj("session") == null

    /** Accepts a changed identity after the person agreed to it. The old session ends with it. */
    fun trustAgain() {
        state = state - "trust" - "session" - "epochs"
    }

    private fun verifyContext(auth: String): Pair<Bundle, Map<String, Any?>> {
        val parsed = parse(auth)
        if (parsed.size != 4 || parsed[0] != "interpoll/dm/bootstrap" || parsed[1] != 1L || Js.stringify(parsed) != auth) {
            throw RejectedMessage("Unsupported handshake")
        }
        val sender = parsed[2].asFields() ?: throw RejectedMessage("Malformed handshake")
        val receiver = parsed[3].asFields() ?: throw RejectedMessage("Malformed handshake")
        val startedHere = sender.obj("binding")?.get("accountId") == me
        val local = Bundle.verify(if (startedHere) sender else receiver, me)
        val peer = Bundle.verify(if (startedHere) receiver else sender, them)
        if (Bundle.bindingText(local.binding) != Bundle.bindingText(own.bundle.binding) || local.prekey != own.bundle.prekey ||
            local.prekeyId != own.bundle.prekeyId) throw RejectedMessage("The handshake is for another device")
        if (sender["selectedOPK"] != null) throw RejectedMessage("Unexpected one-time key")
        return peer to receiver
    }

    private fun admit(info: Epoch, session: Map<String, Any?>?, incoming: Boolean): Map<String, Any?> {
        val before = epochs
        val accepted = before?.obj("accepted").orEmpty()
        if (incoming && info.id in accepted) throw RejectedMessage("Replayed handshake")
        var next: Map<String, Any?>
        if (before == null) {
            if (info.generation != 1L || info.parent != null) throw RejectedMessage("Unknown earlier handshake")
            next = mapOf("current" to info.id, "generation" to 1L, "candidates" to emptyMap<String, Any?>(),
                "accepted" to emptyMap<String, Any?>(), "branches" to emptyMap<String, Any?>())
        } else {
            val candidates = before.obj("candidates").orEmpty()
            if (info.id in candidates) throw RejectedMessage("Known handshake")
            val currentId = before.text("current")
            val current = Epoch.from(candidates[currentId].asFields().orEmpty())
            val generation = before.long("generation")
            next = before
            if (info.generation == generation + 1 && info.parent == currentId) {
                next = next + mapOf("current" to info.id, "generation" to info.generation, "branches" to emptyMap<String, Any?>())
            } else if (info.generation == generation && info.parent == current.parent) {
                if (candidates.values.map { Epoch.from(it.asFields().orEmpty()) }.any {
                        it.generation == info.generation && it.parent == info.parent && it.initiator == info.initiator
                    }) throw RejectedMessage("Conflicting handshake")
                if (session == null) throw RetryMessage("Missing session")
                // Both wrote first at the same time. Both sides settle on the same one of the two.
                if (info.initiator < current.initiator) {
                    next = next + mapOf("current" to info.id, "branches" to before.obj("branches").orEmpty() + (currentId to session))
                }
            } else throw RejectedMessage("Outdated handshake")
        }
        next = next + ("candidates" to next.obj("candidates").orEmpty() + (info.id to info.toFields()))
        if (incoming) next = next + ("accepted" to next.obj("accepted").orEmpty() + (info.id to true))
        return next
    }

    private fun certificate(id: String): Any? = epochs?.obj("candidates")?.get(id).asFields()?.get("certificate")

    /** [peer] is needed for the first message only. */
    fun encrypt(text: String, peer: Bundle?): Envelope {
        val session = state.obj("session")?.let(Ratchet::from)
        var next = state
        if (session == null && epochs != null) throw RejectedMessage("The session is damaged")
        if (peer != null) next = next + ("trust" to continuity(peer))
        var eph: String? = null
        var opkId: String? = null
        val ready = if (session != null) {
            verifyContext(session.auth).first.let(::continuity)
            if (certificate(epochs.orEmpty().text("current")) != session.epoch) throw RejectedMessage("The session is damaged")
            session
        } else {
            requireNotNull(peer) { "No keys for the first message" }
            val auth = Js.stringify(listOf("interpoll/dm/bootstrap", 1, own.bundle.transcript(false), peer.transcript(true)))
            val once = P256.generate()
            val used = state.obj("usedKeys").orEmpty()
            if (peer.oneTimeKeyId != null && peer.oneTimeKeyId in used) throw RetryMessage("Waiting for new keys")
            val secret = P256.agree(own.identityPrivate, peer.prekey) + P256.agree(once.private, peer.identity) +
                P256.agree(once.private, peer.prekey) + (peer.oneTimeKey?.let { P256.agree(once.private, it) } ?: ByteArray(0))
            val fresh = P256.generate()
            val (root, chain) = Ratchet.rootStep(hkdf(secret, null, "WhisperText", 32).hex(), P256.agree(fresh.private, peer.prekey))
            val epoch = Epoch.create(own.signingPrivate, auth, once.public, fresh.public, 1, null)
            next = next + ("epochs" to admit(Epoch.verify(epoch, auth), null, incoming = false))
            peer.oneTimeKeyId?.let { next = next + ("usedKeys" to used + (it to true)) }
            eph = once.public
            opkId = peer.oneTimeKeyId
            Ratchet(fresh.public, fresh.private, peer.prekey, root, chain, "", 0, 0, 0, auth, epoch)
        }
        val (envelope, after) = ready.encrypt(text, own.bundle.identity, eph, opkId)
        state = next + ("session" to after.toFields())
        return envelope
    }

    /** Returns the text. Throws a [ChatException] and changes nothing when the message is not acceptable. */
    fun decrypt(envelope: Envelope): String {
        val (peer, receiver) = verifyContext(envelope.auth)
        val trust = continuity(peer)
        val info = Epoch.verify(envelope.epoch, envelope.auth)
        val before = epochs
        val generation = before?.long("generation") ?: 0
        if (before != null && info.generation < generation) throw RejectedMessage("Retired session")
        val slot = info.id + ":" + envelope.dh + ":" + envelope.n
        val fingerprint = envelope.fingerprint(them, me)
        val accepted = state.obj("received").orEmpty()
        accepted[slot]?.let { if (it == fingerprint) throw DuplicateMessage() else throw RejectedMessage("Two messages for one position") }

        val current = state.obj("session")
        var nextEpochs: Map<String, Any?>
        val ratchet: Ratchet
        val branch: Boolean
        if (envelope.eph != null) {
            val (certifiedEph, certifiedDh) = Epoch.header(envelope.epoch)
            if (info.initiator != them || certifiedEph != envelope.eph || certifiedDh != envelope.dh || envelope.n != 0L || envelope.pn != 0L) {
                throw RejectedMessage("Handshake mismatch")
            }
            nextEpochs = admit(info, current, incoming = true)
            branch = nextEpochs["current"] != info.id
            if (receiver.obj("binding")?.get("accountId") != me || receiver.obj("selectedOPK")?.get("id") as? String != envelope.opkId) {
                throw RejectedMessage("One-time key mismatch")
            }
            val once = envelope.opkId?.let { own.oneTimeKey(it) ?: throw RejectedMessage("The one-time key was already used") }
            val secret = P256.agree(own.prekeyPrivate, peer.identity) + P256.agree(own.identityPrivate, envelope.eph) +
                P256.agree(own.prekeyPrivate, envelope.eph) + (once?.let { P256.agree(it, envelope.eph) } ?: ByteArray(0))
            val (root, chain) = Ratchet.rootStep(hkdf(secret, null, "WhisperText", 32).hex(), P256.agree(own.prekeyPrivate, envelope.dh))
            val fresh = P256.generate()
            ratchet = Ratchet(fresh.public, fresh.private, envelope.dh, root, "", chain, 0, 0, 0, envelope.auth, envelope.epoch)
        } else {
            if (envelope.opkId != null) throw RejectedMessage("Unexpected one-time key")
            if (certificate(info.id) != envelope.epoch) {
                val known = before?.obj("candidates")?.get(before.text("current")).asFields()?.let(Epoch::from)
                val early = (before == null && info.generation == 1L) || (known != null &&
                    ((info.generation == generation && info.parent == known.parent) || (info.generation == generation + 1 && info.parent == known.id)))
                // The handshake is on its way and arrives after this message.
                throw if (early) RetryMessage("Waiting for the first message") else RejectedMessage("Unknown session")
            }
            nextEpochs = before!!
            branch = before["current"] != info.id
            val stored = (if (branch) before.obj("branches")?.get(info.id).asFields() else current) ?: throw RetryMessage("Missing session")
            ratchet = Ratchet.from(stored)
            if (ratchet.epoch != envelope.epoch) throw RetryMessage("Missing session")
        }
        val (text, after) = ratchet.decrypt(envelope, peer.identity)
        if (branch) nextEpochs = nextEpochs + ("branches" to nextEpochs.obj("branches").orEmpty() + (info.id to after.toFields()))
        val positions = accepted + (slot to fingerprint)
        state = state + mapOf("trust" to trust, "epochs" to nextEpochs, "session" to if (branch) current else after.toFields(),
            "received" to positions.entries.drop(maxOf(0, positions.size - 2_000)).associate { it.key to it.value })
        return text
    }

    /** Same number on both phones when nobody sits in between: `getSafetyNumber` on the web. */
    fun safetyNumber(): String? {
        val keys = listOf(own.bundle.signingKey, theirSigningKey ?: return null).sorted()
        val hash = sha256((keys[0] + "|" + keys[1]).toByteArray())
        return (0 until 12).joinToString(" ") { index ->
            val value = ((hash[index * 2].toInt() and 255) shl 8) or (hash[index * 2 + 1].toInt() and 255)
            value.toString().padStart(5, '0')
        }
    }
}
