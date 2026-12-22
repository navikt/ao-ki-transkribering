package no.nav.transkriberit.llm

import no.nav.transkriberit.diagnostics.Diagnostics
import java.util.regex.Matcher

/** Conservative assignment guard: only unchanged source excerpts carry follow-up (frontend/summary_assignments.py). */
object SummaryAssignments {
    private const val NAME = "[A-ZÆØÅ][a-zæøåéèäöü-]+"
    private const val ACTOR = "(?:$NAME)(?:\\s+(?:og|$NAME))*"
    private const val ACTION = "skal|må|bør|vil|lager|lag|utarbeider|utarbeid|oppdaterer|oppdater|" +
        "undersøker|undersøk|avklarer|avklar|oppsummerer|oppsummer|" +
        "forbereder|forbered|presenterer|presenter|følger\\s+opp|følg\\s+opp|" +
        "ser\\s+på|se\\s+på|tar\\s+ansvar|påtar\\s+seg|jobber\\s+med"
    private val ASSIGNMENT = Py.regex("\\b(?<actor>$ACTOR)(?:\\s*\\([^\\n)]{1,80}\\))?\\s*[:,]?\\s+(?<action>(?i:$ACTION))\\b")
    private val RESPONSIBILITY = Py.regex("\\bansvar\\w*\\b", Py.IGNORE_CASE)
    private val TASK_VERB = Py.regex(
        "\\s+(?:(?:også|bare|eventuelt)\\s+)?(?:lage|utarbeide|oppdatere|undersøke|" +
            "avklare|oppsummere|forberede|presentere|skrive|følge\\s+opp|se\\s+på)\\b", Py.IGNORE_CASE,
    )
    private val ROLE = Py.regex("\\b$NAME\\s+(?:(?:er|som)\\s+|\\()(?:prosjektleder|jurist|økonomi\\w*|teknisk\\s+ansvarlig)\\b")
    private val TASK_TITLE = Py.regex(
        "^(?:oppgaver?|oppfølging|arbeidsfordeling|ansvarsfordeling|ansvar|ansvarlige|roller|" +
            "action items|tasks|follow.up)(?:\\b|\\s*[-–:])", Py.IGNORE_CASE,
    )
    private const val SOURCE_TITLE = "Oppfølging – kildeutsagn"
    private val SPEAKER = Py.regex("^[^:\\n]{1,100}:\\s*")
    private val PLAIN_TITLE = Py.regex(
        "(?:kort oppsummering|status|bakgrunn|konklusjon|overordnet konklusjon|" +
            "åpne spørsmål|viktigste uavklarte spørsmål)", Py.IGNORE_CASE,
    )
    private val GENERIC_ACTORS = Py.split(
        "jeg vi du dere han hun de det den dem man alle noen gruppen teamet prosjektet " +
            "deltakerne veilederne dette disse denne her der som så og men for nå nei ja da ikke " +
            "hva hvem hvordan hvilken hvilke et en alt kanskje derfor ellers sånn testen " +
            "simuleringen løsningen kostnadene samtykke piloten",
    ).toSet()
    private val MODALS = setOf("skal", "må", "bør", "vil")

    private val MARKED_HEADING = Py.regex("^(#{1,6})\\s+(.+?)\\s*#*$")
    private val NUMBER_PREFIX = Py.regex("^\\d+[.)]\\s*")
    private val SENTENCE_END = Py.regex("[.!?]$")
    private val NUMBERED = Py.regex("^\\d+[.)]\\s")
    private val FORMATTING = Py.regex("[*_`]")
    private val OBJECT = Py.regex("\\s+[\\w\\[]")
    private val MARKDOWN = Py.regex("([\\\\`*_{}\\[\\]<>#!|])")
    private val LIST_ITEM = Py.regex("^\\s*(?:[-*>]|\\d+[.)])\\s")
    private val MARKDOWN_SECTION = Py.regex("^##\\s+\\d+[.)]\\s+")
    private val SECTION_PREFIX = Py.regex("^(\\s*(?:##\\s+)?(?:\\*\\*)?)\\d+[.)]\\s+")

    /** Instructions supplement a code boundary; they are not treated as validation. */
    val DRAFT_RULES: String = promptTexts("source_processing_0_1").getValue("DRAFT_RULES")

    private fun heading(line: String): Pair<Int, String>? {
        val stripped = Py.strip(line)
        Py.match(MARKED_HEADING, stripped)?.let { return it.group(1).length to Py.sub(NUMBER_PREFIX, it.group(2), "") }
        val plain = Py.strip(Py.sub(NUMBER_PREFIX, stripped, ""), "*_ ")
        if (plain.isNotEmpty() && Py.len(plain) <= 100 && Py.search(SENTENCE_END, plain) == null &&
            (Py.match(TASK_TITLE, plain) != null || PLAIN_TITLE.matcher(plain).matches() ||
                stripped.startsWith("**") && stripped.endsWith("**") || Py.match(NUMBERED, stripped) != null)
        ) return 2 to plain
        return null
    }

    private fun assignmentLike(input: String): Boolean {
        val text = Py.sub(FORMATTING, input, "")
        return Py.search(ASSIGNMENT, text) != null || Py.search(RESPONSIBILITY, text) != null || Py.search(ROLE, text) != null
    }

    private data class Assignment(val actor: String, val action: String, val end: Int)

    private fun concreteFollowUp(utterance: String, match: Assignment): Boolean {
        var end = match.end
        if (Py.casefold(match.action) in MODALS) {
            val verb = Py.matchAt(TASK_VERB, utterance, end) ?: return false
            end = verb.end()
        }
        // An actor/modal, or an unfinished action without an object, is not a task.
        return Py.match(OBJECT, utterance.substring(end)) != null
    }

    private fun assignments(utterance: String): List<Assignment> {
        val matcher: Matcher = ASSIGNMENT.matcher(utterance)
        val result = mutableListOf<Assignment>()
        while (matcher.find()) result += Assignment(matcher.group("actor"), matcher.group("action"), matcher.end())
        return result
    }

    /**
     * Whole utterances, never inferred owners or paraphrased task text. Questions and oversized utterances are
     * omitted, not trimmed into apparently unconditional assignments. Source order and speaker IDs stay.
     */
    fun sourceFollowUp(source: String): List<String> {
        data class Candidate(val generic: Boolean, val index: Int, val quote: String)
        val candidates = mutableListOf<Candidate>()
        val seen = mutableSetOf<String>()
        for (line in Py.splitLines(source)) {
            val quote = Py.strip(line)
            val utterance = SPEAKER.matcher(quote).replaceFirst("")
            val direct = assignments(utterance).filter { match ->
                val words = Py.split(match.actor)
                concreteFollowUp(utterance, match) && (
                    words.any { Py.casefold(it) !in GENERIC_ACTORS } ||
                        ("jeg" in Py.split(Py.casefold(match.actor)) &&
                            (Py.casefold(match.action) !in MODALS || Py.matchAt(TASK_VERB, utterance, match.end) != null))
                    )
            }
            if (quote.isNotEmpty() && Py.len(quote) <= 1200 && '?' !in quote && direct.isNotEmpty() && quote !in seen) {
                seen += quote
                val named = direct.any { match -> Py.split(match.actor).any { Py.casefold(it) !in GENERIC_ACTORS } }
                candidates += Candidate(!named, candidates.size, quote)
            }
        }
        // Prefer explicit named source statements over generic "Vi skal ...", without changing source order.
        return candidates.sortedWith(compareBy({ it.generic }, { it.index })).take(16).sortedBy { it.index }.map { it.quote }
    }

    /** Renders source text as text, not source-supplied links, HTML or formatting. */
    private fun quoteMarkdown(text: String) = Py.sub(MARKDOWN, text) { "\\" + it.group(1) }

    private fun paragraphs(draft: String): List<String> {
        val result = mutableListOf<String>()
        val pending = mutableListOf<String>()
        fun flush() {
            if (pending.isNotEmpty()) {
                result += pending.joinToString(" ")
                pending.clear()
            }
        }
        for (line in Py.splitLines(draft)) {
            if (Py.strip(line).isEmpty() || heading(line) != null) {
                flush()
                result += line
            } else {
                if (Py.match(LIST_ITEM, line) != null) flush()
                pending += Py.strip(line)
            }
        }
        flush()
        return result
    }

    private fun renumberSections(body: String): String {
        var number = 0
        val original = Py.splitLines(body)
        val markdownSections = original.any { Py.match(MARKDOWN_SECTION, it) != null }
        val lines = original.mapIndexed { index, line ->
            val heading = heading(line)
            val prefix = Py.match(SECTION_PREFIX, line)
            val plainListItem = !line.startsWith("## ") &&
                (markdownSections || index > 0 && Py.strip(original[index - 1]).isNotEmpty())
            if (heading != null && heading.first == 2 && prefix != null && !plainListItem) {
                number += 1
                prefix.group(1) + number + ". " + line.substring(prefix.end())
            } else line
        }
        return lines.joinToString("\n")
    }

    fun guard(source: String, draft: String, comprehensive: Boolean): String {
        val kept = mutableListOf<String>()
        var removed = 0
        var blocked: Int? = null
        for (line in paragraphs(draft)) {
            val heading = heading(line)
            if (heading != null && Py.match(TASK_TITLE, heading.second) != null) {
                blocked = heading.first
                removed += 1
                continue
            }
            if (blocked != null) {
                if (heading != null && heading.first <= blocked) {
                    blocked = null
                } else {
                    if (Py.strip(line).isNotEmpty()) removed += 1
                    continue
                }
            }
            if (heading != null) {
                if (!assignmentLike(heading.second)) kept += line else removed += 1
                continue
            }
            val sentences = SentenceSplitter.split(line)
            val retained = sentences.filterNot(::assignmentLike)
            removed += sentences.size - retained.size
            kept += retained.joinToString(" ")
        }
        var body = renumberSections(Py.strip(kept.joinToString("\n")))
        if (kept.none { Py.strip(it).isNotEmpty() && heading(it) == null }) body = ""
        var quotes = if (comprehensive) sourceFollowUp(source) else emptyList()
        if (body.isEmpty() && !comprehensive) quotes = sourceFollowUp(source).filter { Py.split(it).size <= 60 }.take(1)
        if (quotes.isNotEmpty()) {
            if (comprehensive) body += (if (body.isNotEmpty()) "\n\n" else "") + "## " + SOURCE_TITLE + "\n\n"
            body += quotes.joinToString("\n\n") { "> " + quoteMarkdown(it) }
        }
        Diagnostics.event("llm.assignment_guard", "removed" to removed, "source_excerpts" to quotes.size)
        return body
    }
}
