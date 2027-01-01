package social.endless.echo.mobile.core

import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Finds a counter for which sha256(prefix + counter) starts with enough zero bits. Relays ask for
 * this on every new item, so it is written for speed: whole blocks of the prefix are hashed once,
 * nothing is allocated per attempt, and the search is split over the available cores.
 */
internal object ProofOfWork {
    private val K = intArrayOf(
        0x428a2f98, 0x71374491, -0x4a3f0431, -0x164a245b, 0x3956c25b, 0x59f111f1, -0x6dc07d5c, -0x54e3a12b,
        -0x27f85568, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, -0x7f214e02, -0x6423f959, -0x3e640e8c,
        -0x1b64963f, -0x1041b87a, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        -0x67c1aeae, -0x57ce3993, -0x4ffcd838, -0x40a68039, -0x391ff40d, -0x2a586eb9, 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, -0x7e3d36d2, -0x6d8dd37b,
        -0x5d40175f, -0x57e599b5, -0x3db47490, -0x3893ae5d, -0x2e6d17e7, -0x2966f9dc, -0x0bf1ca7b, 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, -0x7b3787ec, -0x7338fdf8, -0x6f410006, -0x5baf9315, -0x41065c09, -0x398e870e,
    )
    private val INITIAL = intArrayOf(
        0x6a09e667, -0x4498517b, 0x3c6ef372, -0x5ab00ac6, 0x510e527f, -0x64fa9774, 0x1f83d9ab, 0x5be0cd19,
    )

    private fun compress(state: IntArray, block: ByteArray, offset: Int, w: IntArray) {
        for (t in 0 until 16) {
            val i = offset + t * 4
            w[t] = ((block[i].toInt() and 255) shl 24) or ((block[i + 1].toInt() and 255) shl 16) or
                ((block[i + 2].toInt() and 255) shl 8) or (block[i + 3].toInt() and 255)
        }
        for (t in 16 until 64) {
            val x = w[t - 15]
            val y = w[t - 2]
            w[t] = w[t - 16] + (((x ushr 7) or (x shl 25)) xor ((x ushr 18) or (x shl 14)) xor (x ushr 3)) +
                w[t - 7] + (((y ushr 17) or (y shl 15)) xor ((y ushr 19) or (y shl 13)) xor (y ushr 10))
        }
        var a = state[0]
        var b = state[1]
        var c = state[2]
        var d = state[3]
        var e = state[4]
        var f = state[5]
        var g = state[6]
        var h = state[7]
        for (t in 0 until 64) {
            val t1 = h + (((e ushr 6) or (e shl 26)) xor ((e ushr 11) or (e shl 21)) xor ((e ushr 25) or (e shl 7))) +
                ((e and f) xor (e.inv() and g)) + K[t] + w[t]
            val t2 = (((a ushr 2) or (a shl 30)) xor ((a ushr 13) or (a shl 19)) xor ((a ushr 22) or (a shl 10))) +
                ((a and b) xor (a and c) xor (b and c))
            h = g
            g = f
            f = e
            e = d + t1
            d = c
            c = b
            b = a
            a = t1 + t2
        }
        state[0] += a
        state[1] += b
        state[2] += c
        state[3] += d
        state[4] += e
        state[5] += f
        state[6] += g
        state[7] += h
    }

    private class Attempt(prefix: ByteArray, private val radix: Int) {
        private val w = IntArray(64)
        private val midstate = INITIAL.copyOf()
        private val state = IntArray(8)
        private val whole = prefix.size / 64 * 64
        private val rest = prefix.size - whole
        private val total = prefix.size
        private val tail = ByteArray(128)
        private val digits = ByteArray(20)

        init {
            for (offset in 0 until whole step 64) compress(midstate, prefix, offset, w)
            prefix.copyInto(tail, 0, whole)
        }

        fun zeroBits(counter: Long): Int {
            var value = counter
            var count = 0
            do {
                val digit = (value % radix).toInt()
                digits[count++] = (if (digit < 10) 48 + digit else 87 + digit).toByte()
                value /= radix
            } while (value > 0)
            for (i in 0 until count) tail[rest + i] = digits[count - 1 - i]
            val end = rest + count
            val size = if (end + 9 <= 64) 64 else 128
            tail[end] = 0x80.toByte()
            for (i in end + 1 until size - 4) tail[i] = 0
            val bits = (total + count) * 8
            tail[size - 4] = (bits ushr 24).toByte()
            tail[size - 3] = (bits ushr 16).toByte()
            tail[size - 2] = (bits ushr 8).toByte()
            tail[size - 1] = bits.toByte()
            midstate.copyInto(state)
            compress(state, tail, 0, w)
            if (size == 128) compress(state, tail, 64, w)
            return Integer.numberOfLeadingZeros(state[0])
        }
    }

    fun zeroBits(prefix: String, counter: Long, radix: Int = 10): Int =
        Attempt(prefix.toByteArray(Charsets.UTF_8), radix).zeroBits(counter)

    /** Blocks until solved. Stops early when the calling thread is interrupted. */
    fun solve(
        prefix: String, bits: Int, radix: Int = 10,
        workers: Int = (Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, 4),
    ): Long {
        // A relay names some difficulties, so never let one keep the phone busy for minutes.
        require(bits in 1..26) { "Unreasonable difficulty" }
        val bytes = prefix.toByteArray(Charsets.UTF_8)
        // Always the smallest answer: a record that is sent again has to be the same, and relays refuse a changed one.
        val best = AtomicLong(Long.MAX_VALUE)
        val stopped = AtomicBoolean()
        val threads = (0 until workers).map { worker ->
            thread(name = "echo-pow-$worker", priority = Thread.NORM_PRIORITY - 1) {
                val attempt = Attempt(bytes, radix)
                var counter = worker.toLong()
                while (counter < best.get() && !stopped.get()) {
                    if (attempt.zeroBits(counter) >= bits) {
                        val mine = counter
                        best.updateAndGet { minOf(it, mine) }
                    }
                    counter += workers
                }
            }
        }
        try {
            threads.forEach(Thread::join)
        } catch (interrupted: InterruptedException) {
            stopped.set(true)
            throw interrupted
        }
        return best.get()
    }

    /** shared-validation/contentPow.js */
    const val CONTENT_BITS = 20

    fun contentPrefix(kind: String, id: String, createdAt: Long, authorId: String): String {
        val input = listOf("interpoll.content-pow.v1", kind, id, createdAt.toString(), authorId).joinToString("|")
        return sha256Hex(encodeUriComponent(input)).take(32) + ":"
    }

    private fun encodeUriComponent(text: String): String = URLEncoder.encode(text, "UTF-8")
        .replace("+", "%20").replace("%21", "!").replace("%27", "'")
        .replace("%28", "(").replace("%29", ")").replace("%7E", "~")

    /** src/utils/votePow.ts */
    const val VOTE_BITS = 18
}
