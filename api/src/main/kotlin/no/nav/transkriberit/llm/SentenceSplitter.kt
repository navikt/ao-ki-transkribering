package no.nav.transkriberit.llm

/**
 * Port of the `sentence_splitter` package (Moses heuristics by Philipp Koehn and Josh Schroeder) with its
 * Norwegian non-breaking prefixes. Sentence boundaries decide which claims are checked and removed, so
 * the output must equal the Python library's.
 */
object SentenceSplitter {
    private const val STARTER = "['\"(\\[\\u00bf\\u00A1\\p{Pi}]*[\\p{Lu}\\p{Lo}]"
    private val questionOrExclamation = Py.regex("([?!]) +($STARTER)")
    private val multiDots = Py.regex("(\\.[\\.]+) +($STARTER)")
    private val quotedEnd = Py.regex(
        "([?!\\.][\\ ]*['\")\\]\\p{Pf}]+) +(['\"(\\[\\u00bf\\u00A1\\p{Pi}]*[\\ ]*[\\p{Lu}\\p{Lo}])",
    )
    private val starterPunctuation = Py.regex("([?!\\.]) +(['\"\\[\\u00bf\\u00A1\\p{Pi}]+[\\ ]*[\\p{Lu}\\p{Lo}])")
    private val spaces = Py.regex(" +")
    private val period = Py.regex("([\\w\\.\\-]*)(['\"\\)\\]\\%\\p{Pf}]*)(\\.+)$")
    private val acronym = Py.regex("(\\.)[\\p{Lu}\\p{Lo}\\-]+(\\.+)$")
    private val nextStarter = Py.regex("^([ ]*['\"(\\[\\u00bf\\u00A1\\p{Pi}]*[ ]*[\\p{Lu}\\p{Lo}0-9])")
    private val number = Py.regex("^[0-9]+")

    private enum class Prefix { DEFAULT, NUMERIC_ONLY }

    private val prefixes: Map<String, Prefix> = buildMap {
        val source = SentenceSplitter::class.java.getResourceAsStream("/summary/non_breaking_prefixes_no.txt")
            ?: error("Missing non-breaking prefix file")
        val comment = Py.regex("#.*", Py.FLAGS or java.util.regex.Pattern.DOTALL)
        source.bufferedReader(Charsets.UTF_8).useLines { lines ->
            for (line in lines) {
                val type = if ("#NUMERIC_ONLY#" in line) Prefix.NUMERIC_ONLY else Prefix.DEFAULT
                val prefix = Py.strip(Py.sub(comment, line, ""))
                if (prefix.isNotEmpty()) put(prefix, type)
            }
        }
    }

    fun split(input: String): List<String> {
        if (input.isEmpty()) return emptyList()
        var text = input
        for (pattern in listOf(questionOrExclamation, multiDots, quotedEnd, starterPunctuation)) {
            text = Py.sub(pattern, text) { it.group(1) + "\n" + it.group(2) }
        }
        val words = spaces.split(text, -1).toMutableList()
        val out = StringBuilder()
        for (i in 0 until words.size - 1) {
            val match = Py.search(period, words[i])
            if (match != null) {
                val prefix = match.group(1)
                val startingPunct = match.group(2)
                val type = prefixes[prefix]
                if (prefix.isNotEmpty() && type == Prefix.DEFAULT && startingPunct.isEmpty()) {
                    // A known honorific: no break.
                } else if (Py.search(acronym, words[i]) != null) {
                    // An upper case acronym: no break.
                } else if (Py.search(nextStarter, words[i + 1]) != null) {
                    val numeric = prefix.isNotEmpty() && type == Prefix.NUMERIC_ONLY && startingPunct.isEmpty() &&
                        Py.search(number, words[i + 1]) != null
                    if (!numeric) words[i] = words[i] + "\n"
                }
            }
            out.append(words[i]).append(' ')
        }
        out.append(words.last())
        var result = Py.sub(spaces, out.toString(), " ")
        result = result.replace("\n ", "\n").replace(" \n", "\n")
        return Py.strip(result).split('\n')
    }
}
