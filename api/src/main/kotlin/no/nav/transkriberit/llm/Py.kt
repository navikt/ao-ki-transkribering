package no.nav.transkriberit.llm

import java.math.BigDecimal
import java.math.BigInteger
import java.util.regex.Matcher
import java.util.regex.Pattern

/**
 * Python string, regex and JSON semantics the summary engine depends on. Prompts, chunk boundaries and
 * model payloads must match the recordings in tests/golden byte for byte, so these differ from Kotlin's defaults on purpose.
 */
internal object Py {
    /** Makes java.util.regex behave like Python's `re` on str patterns: Unicode `\w`/`\b`, only `\n` ends lines. */
    const val FLAGS = Pattern.UNICODE_CHARACTER_CLASS or Pattern.UNIX_LINES
    const val IGNORE_CASE = FLAGS or Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE

    fun regex(pattern: String, flags: Int = FLAGS): Pattern = Pattern.compile(pattern, flags)

    fun isSpace(c: Char) = c.isWhitespace() || c == '\u0085'

    fun strip(s: String): String {
        var start = 0
        var end = s.length
        while (start < end && isSpace(s[start])) start++
        while (end > start && isSpace(s[end - 1])) end--
        return s.substring(start, end)
    }

    fun strip(s: String, chars: String) = s.trim { it in chars }

    /** `str.split()` without arguments. */
    fun split(s: String): List<String> {
        val words = mutableListOf<String>()
        var start = -1
        for (i in s.indices) {
            if (isSpace(s[i])) {
                if (start >= 0) {
                    words += s.substring(start, i)
                    start = -1
                }
            } else if (start < 0) {
                start = i
            }
        }
        if (start >= 0) words += s.substring(start)
        return words
    }

    private fun isLineBreak(c: Char) = c in "\n\r\u000b\u000c\u001c\u001d\u001e\u0085\u2028\u2029"

    fun splitLines(s: String, keepEnds: Boolean = false): List<String> {
        val lines = mutableListOf<String>()
        var start = 0
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (isLineBreak(c)) {
                val breakEnd = if (c == '\r' && i + 1 < s.length && s[i + 1] == '\n') i + 2 else i + 1
                lines += s.substring(start, if (keepEnds) breakEnd else i)
                start = breakEnd
                i = breakEnd
            } else {
                i++
            }
        }
        if (start < s.length) lines += s.substring(start)
        return lines
    }

    /** Length in code points, as Python's `len`. */
    fun len(s: String) = s.codePointCount(0, s.length)

    /** UTF-16 index of code point [cp], clamped to the string. */
    fun index(s: String, cp: Int): Int = when {
        cp <= 0 -> 0
        cp >= len(s) -> s.length
        else -> s.offsetByCodePoints(0, cp)
    }

    /** `s[:cp]` with a code point index. */
    fun prefix(s: String, cp: Int) = s.substring(0, index(s, cp))

    /** `s.rfind(sub, start)` with code point indexes; -1 when absent. */
    fun rfind(s: String, sub: Char, startCp: Int): Int {
        val found = s.lastIndexOf(sub)
        return if (found >= 0 && found >= index(s, startCp)) s.codePointCount(0, found) else -1
    }

    fun utf8Length(s: String) = s.toByteArray(Charsets.UTF_8).size

    fun casefold(s: String) = s.uppercase().lowercase()

    /** Python `str.format` with keyword fields, in one pass so substituted text is never re-scanned. */
    fun format(template: String, values: Map<String, String>): String {
        val out = StringBuilder()
        var i = 0
        while (i < template.length) {
            val c = template[i]
            when {
                template.startsWith("{{", i) -> { out.append('{'); i += 2 }
                template.startsWith("}}", i) -> { out.append('}'); i += 2 }
                c == '{' -> {
                    val end = template.indexOf('}', i)
                    require(end > i) { "Unterminated format field" }
                    val name = template.substring(i + 1, end)
                    out.append(values[name] ?: throw IllegalArgumentException("Missing format field $name"))
                    i = end + 1
                }
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }

    /** Python's `pattern.match(s, pos)`: anchored at [pos], while lookbehind and `\b` see the whole string. */
    fun matchAt(pattern: Pattern, s: String, pos: Int): Matcher? =
        pattern.matcher(s).region(pos, s.length).useTransparentBounds(true).useAnchoringBounds(false)
            .takeIf { it.lookingAt() }

    fun match(pattern: Pattern, s: String): Matcher? = pattern.matcher(s).takeIf { it.lookingAt() }

    fun search(pattern: Pattern, s: String): Matcher? = pattern.matcher(s).takeIf { it.find() }

    fun sub(pattern: Pattern, s: String, replacement: (Matcher) -> String): String {
        val matcher = pattern.matcher(s)
        val out = StringBuilder()
        while (matcher.find()) matcher.appendReplacement(out, Matcher.quoteReplacement(replacement(matcher)))
        matcher.appendTail(out)
        return out.toString()
    }

    fun sub(pattern: Pattern, s: String, replacement: String) = sub(pattern, s) { replacement }
}

/** `json.dumps` with `ensure_ascii=False`; [compact] selects `separators=(",", ":")`. Int map keys become strings. */
internal object PyJson {
    fun dumps(value: Any?, compact: Boolean = true, sortKeys: Boolean = false): String {
        val out = StringBuilder()
        write(out, value, if (compact) "," else ", ", if (compact) ":" else ": ", sortKeys)
        return out.toString()
    }

    private fun write(out: StringBuilder, value: Any?, item: String, key: String, sort: Boolean) {
        when (value) {
            null -> out.append("null")
            is String -> string(out, value)
            is Boolean -> out.append(if (value) "true" else "false")
            is Int, is Long, is Short, is Byte, is BigInteger -> out.append(value.toString())
            is Double -> out.append(float(value))
            is Float -> out.append(float(value.toDouble()))
            is BigDecimal -> out.append(float(value.toDouble()))
            is Map<*, *> -> {
                out.append('{')
                val entries = value.entries.map { it.key.toString() to it.value }
                (if (sort) entries.sortedBy { it.first } else entries).forEachIndexed { i, (k, v) ->
                    if (i > 0) out.append(item)
                    string(out, k)
                    out.append(key)
                    write(out, v, item, key, sort)
                }
                out.append('}')
            }
            is Iterable<*> -> {
                out.append('[')
                value.forEachIndexed { i, v ->
                    if (i > 0) out.append(item)
                    write(out, v, item, key, sort)
                }
                out.append(']')
            }
            else -> throw IllegalArgumentException("Unsupported JSON value ${value.javaClass.simpleName}")
        }
    }

    private fun float(value: Double): String = when {
        value.isNaN() -> "NaN"
        value == Double.POSITIVE_INFINITY -> "Infinity"
        value == Double.NEGATIVE_INFINITY -> "-Infinity"
        else -> {
            val text = value.toString()
            val e = text.indexOf('E')
            if (e < 0) text else {
                // Python's repr writes 1e-05 and 1.5e+20.
                val mantissa = text.substring(0, e).removeSuffix(".0")
                val exponent = text.substring(e + 1).toInt()
                mantissa + "e" + (if (exponent < 0) "-" else "+") + Math.abs(exponent).toString().padStart(2, '0')
            }
        }
    }

    private fun string(out: StringBuilder, s: String) {
        out.append('"')
        for (c in s) {
            when (c) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000c' -> out.append("\\f")
                else -> if (c < ' ') out.append("\\u%04x".format(c.code)) else out.append(c)
            }
        }
        out.append('"')
    }
}
