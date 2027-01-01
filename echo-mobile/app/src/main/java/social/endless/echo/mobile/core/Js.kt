package social.endless.echo.mobile.core

/**
 * JSON exactly as JavaScript writes it. Signatures cover these bytes, and Android's org.json
 * escapes '/' and may reorder keys, so it cannot be used for anything that is signed or hashed.
 *
 * Objects are [Map] (insertion order is kept), arrays are [List], integers are [Long].
 */
internal object Js {
    /** Leaves a field out, like `undefined`. */
    object Undefined

    fun stringify(value: Any?): String = StringBuilder().also { write(it, value) }.toString()

    private fun write(out: StringBuilder, value: Any?) {
        when (value) {
            null -> out.append("null")
            is String -> quote(out, value)
            is Boolean -> out.append(value)
            is Int, is Long -> out.append(value.toString())
            is Double -> if (value == Math.rint(value) && Math.abs(value) < 9.0e15) out.append(value.toLong()) else out.append(value)
            is Map<*, *> -> {
                out.append('{')
                var first = true
                value.forEach { (key, item) ->
                    if (item === Undefined) return@forEach
                    if (!first) out.append(',')
                    first = false
                    quote(out, key as String)
                    out.append(':')
                    write(out, item)
                }
                out.append('}')
            }
            is List<*> -> {
                out.append('[')
                value.forEachIndexed { index, item ->
                    if (index > 0) out.append(',')
                    write(out, if (item === Undefined) null else item)
                }
                out.append(']')
            }
            else -> throw IllegalArgumentException("Not JSON: " + value.javaClass)
        }
    }

    private fun quote(out: StringBuilder, text: String) {
        out.append('"')
        text.forEachIndexed { index, c ->
            when {
                c == '"' -> out.append("\\\"")
                c == '\\' -> out.append("\\\\")
                c == '\n' -> out.append("\\n")
                c == '\r' -> out.append("\\r")
                c == '\t' -> out.append("\\t")
                c == '\b' -> out.append("\\b")
                c == '\u000C' -> out.append("\\f")
                c < ' ' -> escape(out, c)
                // JavaScript escapes surrogates that are not part of a pair.
                c.isHighSurrogate() && text.getOrNull(index + 1)?.isLowSurrogate() != true -> escape(out, c)
                c.isLowSurrogate() && text.getOrNull(index - 1)?.isHighSurrogate() != true -> escape(out, c)
                else -> out.append(c)
            }
        }
        out.append('"')
    }

    private fun escape(out: StringBuilder, c: Char) {
        out.append("\\u").append(c.code.toString(16).padStart(4, '0'))
    }

    private val envelopeFields = setOf("_hash", "_sig", "_pub", "_pow")

    /** `canonicalJSON` from shared-validation/canonical.js: sorted keys, derived envelope fields left out. */
    fun canonical(fields: Map<String, Any?>): String =
        stringify(sorted(fields.filterKeys { it !in envelopeFields }))

    private fun sorted(value: Any?): Any? = when (value) {
        // String order in Kotlin and JavaScript is the same: by UTF-16 unit.
        is Map<*, *> -> LinkedHashMap<String, Any?>().apply {
            value.keys.map { it as String }.sorted().forEach { put(it, sorted(value[it])) }
        }
        is List<*> -> value.map(::sorted)
        else -> value
    }

    class ParseException(message: String) : IllegalArgumentException(message)

    fun parse(text: String): Any? {
        val reader = Reader(text)
        val value = reader.value(0)
        reader.space()
        if (reader.at < text.length) throw ParseException("Trailing characters")
        return value
    }

    @Suppress("UNCHECKED_CAST")
    fun parseObject(text: String): Map<String, Any?> =
        parse(text) as? Map<String, Any?> ?: throw ParseException("Expected an object")

    private class Reader(val text: String) {
        var at = 0

        fun space() {
            while (at < text.length && text[at] in " \t\r\n") at++
        }

        private fun next(): Char = text.getOrNull(at++) ?: throw ParseException("Unexpected end")

        fun value(depth: Int): Any? {
            if (depth > 64) throw ParseException("Nested too deeply")
            space()
            val c = text.getOrNull(at) ?: throw ParseException("Unexpected end")
            return when {
                c == '{' -> fields(depth)
                c == '[' -> items(depth)
                c == '"' -> { at++; string() }
                c == 't' -> word("true", true)
                c == 'f' -> word("false", false)
                c == 'n' -> word("null", null)
                c == '-' || c.isDigit() -> number()
                else -> throw ParseException("Unexpected '$c'")
            }
        }

        private fun fields(depth: Int): Map<String, Any?> {
            at++
            val fields = LinkedHashMap<String, Any?>()
            space()
            if (text.getOrNull(at) == '}') { at++; return fields }
            while (true) {
                space()
                if (next() != '"') throw ParseException("Expected a key")
                val key = string()
                space()
                if (next() != ':') throw ParseException("Expected ':'")
                fields[key] = value(depth + 1)
                space()
                when (next()) {
                    ',' -> continue
                    '}' -> return fields
                    else -> throw ParseException("Expected ',' or '}'")
                }
            }
        }

        private fun items(depth: Int): List<Any?> {
            at++
            val items = ArrayList<Any?>()
            space()
            if (text.getOrNull(at) == ']') { at++; return items }
            while (true) {
                items += value(depth + 1)
                space()
                when (next()) {
                    ',' -> continue
                    ']' -> return items
                    else -> throw ParseException("Expected ',' or ']'")
                }
            }
        }

        private fun <T> word(word: String, value: T): T {
            if (!text.startsWith(word, at)) throw ParseException("Unexpected word")
            at += word.length
            return value
        }

        private fun number(): Any {
            val start = at
            while (at < text.length && (text[at].isDigit() || text[at] in "+-.eE")) at++
            val raw = text.substring(start, at)
            return raw.toLongOrNull() ?: raw.toDoubleOrNull() ?: throw ParseException("Bad number")
        }

        private fun string(): String {
            val out = StringBuilder()
            while (true) {
                var run = at
                while (run < text.length && text[run] != '"' && text[run] != '\\') run++
                out.append(text, at, run)
                at = run
                if (next() == '"') return out.toString()
                when (val e = next()) {
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    't' -> out.append('\t')
                    'b' -> out.append('\b')
                    'f' -> out.append('\u000C')
                    'u' -> {
                        if (at + 4 > text.length) throw ParseException("Bad escape")
                        out.append((text.substring(at, at + 4).toIntOrNull(16) ?: throw ParseException("Bad escape")).toChar())
                        at += 4
                    }
                    '"', '\\', '/' -> out.append(e)
                    else -> throw ParseException("Bad escape")
                }
            }
        }
    }
}

internal fun Map<String, Any?>.text(key: String): String = this[key] as? String ?: ""
internal fun Map<String, Any?>.long(key: String): Long = (this[key] as? Number)?.toLong() ?: 0

@Suppress("UNCHECKED_CAST")
internal fun Map<String, Any?>.obj(key: String): Map<String, Any?>? = this[key] as? Map<String, Any?>
