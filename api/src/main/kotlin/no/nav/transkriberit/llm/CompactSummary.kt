package no.nav.transkriberit.llm

import no.nav.transkriberit.diagnostics.Diagnostics
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestClientResponseException

/** Full-source drafting with a compact, bounded review instead of exhaustive checks (frontend/compact_summary.py). */
class CompactSummary(private val limits: LlmLimits) {
    private data class Claim(val id: Long, val text: String) {
        fun toMap() = linkedMapOf<String, Any?>("id" to id, "text" to text)
    }

    private class Review(val issues: List<Map<String, Any?>>, val missingTopics: List<Map<String, Any?>>) {
        fun toMap() = linkedMapOf<String, Any?>("issues" to issues, "missing_topics" to missingTopics)
    }

    internal fun reviewPayload(source: Sources, draft: String, claims: List<Map<String, Any?>>, instructions: String,
                               comprehensive: Boolean): String {
        val schema = SummaryJson.schema("CompactReview")
        val ids = claims.map { it["id"] }
        SummaryJson.map(schema, "properties", "accepted").apply {
            put("minItems", ids.size)
            put("maxItems", ids.size)
        }
        SummaryJson.map(schema, "\$defs", "ReviewConflict", "properties", "id")["enum"] = ids
        val sourceIds = source.keys.sorted()
        // Contiguous ranges avoid huge enums while retaining exact membership checks.
        for (name in listOf("ReviewConflict", "ReviewGap")) {
            val item = SummaryJson.map(schema, "\$defs", name, "properties", "source_ids", "items")
            if (sourceIds.isNotEmpty() && sourceIds == (sourceIds.first()..sourceIds.last()).toList()) {
                item["minimum"] = sourceIds.first()
                item["maximum"] = sourceIds.last()
            } else {
                item["enum"] = sourceIds
            }
        }
        return Grounding.json(linkedMapOf(
            "source" to source, "draft" to draft, "claims" to claims, "selected_instructions" to instructions,
            "check_coverage" to comprehensive, "response_schema" to schema,
        ))
    }

    private fun ids(value: Any?) = (value as List<*>).map { identifier(it, mutableSetOf(), 1)!! }

    private fun review(summary: Summary, source: String, draft: String): Review {
        val spans = Grounding.sources(source)
        val claims = Py.splitLines(draft).filter { Py.strip(it).isNotEmpty() }
            .flatMap { SentenceSplitter.split(Py.strip(it)) }.filter { Py.strip(it).isNotEmpty() }
            .mapIndexed { index, sentence -> Claim(index.toLong(), sentence) }
        if (claims.isEmpty()) throw TranscriptProcessingException("Modellen ga et tomt referat.")
        val instructions = summary.build("").toList().joinToString("\n") + summary.extraDraftRules
        val accepted = mutableSetOf<Long>()
        val conflicts = LinkedHashMap<Long, MutableList<String>>()
        val gaps = mutableListOf<Map<String, Any?>>()
        for (batch in claims.chunked(128)) {
            fun build(part: Sources, selected: List<Claim>) =
                REVIEW_SYSTEM to reviewPayload(part, draft, selected.map(Claim::toMap), instructions, summary.comprehensive)

            val parts = summary.groups(spans, { build(it, batch) }, summary.budget(REVIEW_TOKENS) - 256, maxSources = 65536)
            val pending = ArrayDeque(parts.map { it to batch })
            while (pending.isNotEmpty()) {
                val (part, selected) = pending.removeFirst()
                val selectedIds = selected.map(Claim::id).toSet()
                val (system, user) = build(part, selected)
                val report = try {
                    summary.structured(system, user, Schemas.compactReview, { report ->
                        if ((report["accepted"] as List<*>).size != selected.size) throw SourceCheckException("Incomplete compact review")
                        val conflictIds = (report["conflicts"] as List<*>).map { identifier((it as Map<*, *>)["id"], mutableSetOf(), 0)!! }
                        if ((conflictIds.toSet() - selectedIds).isNotEmpty()) throw SourceCheckException("Invalid conflict claim ids")
                        for (item in (report["conflicts"] as List<*>) + (report["missing_topics"] as List<*>)) {
                            Grounding.references(ids((item as Map<*, *>)["source_ids"]), part)
                        }
                    }, maxTokens = REVIEW_TOKENS)
                } catch (exception: IncompleteModelResponse) {
                    when {
                        part.size > 1 -> {
                            val records = part.entries.toList()
                            val middle = records.size / 2
                            pending.addFirst(sources(records.subList(middle, records.size)) to selected)
                            pending.addFirst(sources(records.subList(0, middle)) to selected)
                        }
                        selected.size > 1 -> {
                            val middle = selected.size / 2
                            pending.addFirst(part to selected.subList(middle, selected.size))
                            pending.addFirst(part to selected.subList(0, middle))
                        }
                        else -> throw exception
                    }
                    Diagnostics.event("llm.verification_split", "stage" to "CompactReview", "sources" to part.size, "claims" to selected.size)
                    continue
                }
                selected.zip(report["accepted"] as List<*>).filter { it.second == true }.forEach { accepted += it.first.id }
                for (item in report["conflicts"] as List<*>) {
                    item as Map<*, *>
                    conflicts.getOrPut(identifier(item["id"], mutableSetOf(), 0)!!) { mutableListOf() } +=
                        Grounding.references(ids(item["source_ids"]), spans)
                }
                if (summary.comprehensive) {
                    for (item in report["missing_topics"] as List<*>) {
                        item as Map<*, *>
                        gaps += linkedMapOf("topic" to item["topic"], "source_quotes" to Grounding.references(ids(item["source_ids"]), spans))
                    }
                }
            }
        }
        val issues = claims.filter { it.id !in accepted || it.id in conflicts }.map {
            linkedMapOf<String, Any?>("claim" to it.text, "source_quotes" to (conflicts[it.id] ?: emptyList<String>()),
                "instruction" to CORRECTION_INSTRUCTION)
        }
        return Review(issues, gaps)
    }

    private fun sources(entries: List<Map.Entry<Long, String>>): Sources =
        LinkedHashMap<Long, String>().apply { entries.forEach { put(it.key, it.value) } }

    fun generate(text: String, build: PromptBuilder, model: String?, call: ModelCall, count: TokenCounter?,
                 maxTokens: Int?, comprehensive: Boolean = true, emit: Emit) {
        val summary = Summary(build, model, call, count, maxTokens, comprehensive, limits,
            maxCalls = MAX_CALLS, extraDraftRules = SummaryAssignments.DRAFT_RULES)
        var supportedDraft: Pair<String, Int>? = null

        fun incompleteResult(reason: String) {
            val (draft, gaps) = supportedDraft!!
            Diagnostics.event("llm.summary_incomplete", "mode" to "compact", "reason" to reason, "missing_topics" to gaps)
            emit(SummaryEvent.Done(draft, listOf(
                "Referatet kan være ufullstendig. Viser siste utkast som besto påstandskontrollen. " +
                    "Kontroller at viktige temaer er med ved å sammenligne med transkripsjonen før bruk.",
            )))
        }

        for (attempt in 0 until 4) {
            try {
                val (system, user) = build(text)
                var items: List<EvidenceItem> = emptyList()
                if (summary.sizer.tokens(system + Grounding.draftRules(text) + SummaryAssignments.DRAFT_RULES, user) > summary.budget(maxTokens)) {
                    items = summary.extract(text, emit)
                }
                var corrections: Review? = null
                var previous: String? = null
                for (revision in 0 until 2) {
                    emit(SummaryEvent.Progress(if (revision == 0) "Skriver referat …" else "Retter påstander og manglende temaer …"))
                    var draft = summary.draft(text, items, corrections?.toMap(), previous)
                    draft = SummaryAssignments.guard(text, draft, comprehensive)
                    if (Py.strip(draft).isEmpty()) throw TranscriptProcessingException("Referatet mangler dokumentert innhold. Prøv igjen.")
                    emit(SummaryEvent.Progress("Kontrollerer referatet mot originalen …"))
                    var review = review(summary, text, draft)
                    if (review.issues.isNotEmpty()) {
                        val filtered = Grounding.removeUnsupported(draft, review.issues.map { it["claim"] as String })
                        if (filtered.isNotEmpty() && filtered != draft) {
                            emit(SummaryEvent.Progress("Fjerner udokumenterte setninger og kontrollerer på nytt …"))
                            draft = SummaryAssignments.guard(text, filtered, comprehensive)
                            review = review(summary, text, draft)
                        }
                    }
                    corrections = review
                    Diagnostics.event("llm.summary_audit", "mode" to "compact", "revision" to revision,
                        "unsupported" to review.issues.size, "missing_topics" to review.missingTopics.size)
                    if (review.issues.isEmpty() && review.missingTopics.isEmpty()) {
                        emit(SummaryEvent.Done(draft))
                        return
                    }
                    if (review.issues.isEmpty()) supportedDraft = draft to review.missingTopics.size
                    previous = draft
                }
                val last = corrections!!
                if (supportedDraft != null) {
                    incompleteResult(if (last.issues.isEmpty()) "coverage" else "repair_unsupported")
                    return
                }
                Diagnostics.event("llm.summary_rejected", "mode" to "compact",
                    "reason" to if (last.issues.isNotEmpty()) "unsupported_claims" else "missing_topics",
                    "unsupported" to last.issues.size, "missing_topics" to last.missingTopics.size)
                if (last.issues.isNotEmpty()) {
                    throw TranscriptProcessingException(
                        "Referatet inneholder fortsatt påstander som ikke kunne bekreftes i samtalen, selv etter retting. Prøv igjen.",
                    )
                }
            } catch (exception: RestClientResponseException) {
                if (supportedDraft != null) {
                    incompleteResult("repair_model_error")
                    return
                }
                if (!isContextError(exception) || attempt == 3) throw exception
                summary.scale /= 2
                emit(SummaryEvent.Progress("Tilpasser kildedelene til modellens kontekst …"))
            } catch (exception: IncompleteModelResponse) {
                if (supportedDraft != null) {
                    incompleteResult("repair_truncated")
                    return
                }
                throw TranscriptProcessingException("Modellen nådde svargrensen. Et ufullstendig referat vises ikke.")
            } catch (exception: TranscriptProcessingException) {
                if (supportedDraft == null) throw exception
                incompleteResult("repair_failed")
                return
            } catch (exception: ResourceAccessException) {
                if (supportedDraft == null) throw exception
                incompleteResult("repair_failed")
                return
            }
        }
    }

    private companion object {
        const val REVIEW_TOKENS = 768
        const val MAX_CALLS = 16
        val REVIEW_SYSTEM = Grounding.texts.getValue("REVIEW_SYSTEM")
        val CORRECTION_INSTRUCTION = Grounding.texts.getValue("CORRECTION_INSTRUCTION")
    }
}
