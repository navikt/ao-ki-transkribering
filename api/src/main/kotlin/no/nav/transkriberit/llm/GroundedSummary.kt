package no.nav.transkriberit.llm

import tools.jackson.core.JacksonException
import tools.jackson.databind.json.JsonMapper
import java.math.BigInteger

/** A fixed, content-free validation code; it is safe to log and to send back to the model. */
class SourceCheckException(message: String) : RuntimeException(message)

/** Pydantic's error types for a strict model, as the retry feedback names them. */
class SchemaException(val types: Set<String>) : RuntimeException("schema")

internal object SummaryJson {
    val mapper: JsonMapper = JsonMapper.builder().build()

    /** Parses with key order kept and integers as Int, Long or BigInteger. */
    fun parse(text: String): Any? = mapper.readValue(text, Any::class.java)

    @Suppress("UNCHECKED_CAST")
    fun schema(name: String): MutableMap<String, Any?> {
        val source = SummaryJson::class.java.getResourceAsStream("/summary/$name.json") ?: error("Missing schema $name")
        return source.use { mapper.readValue(it, LinkedHashMap::class.java) } as MutableMap<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    fun map(value: Any?, vararg path: String): MutableMap<String, Any?> =
        path.fold(value) { node, key -> (node as Map<String, Any?>)[key] } as MutableMap<String, Any?>
}

/** A source reference or claim ID after `_identifier`: Long.MAX_VALUE stands in for integers beyond Long. */
internal fun identifier(value: Any?, errors: MutableSet<String>, minimum: Long): Long? {
    val number: Long? = when (value) {
        is Int -> value.toLong()
        is Long -> value
        is BigInteger -> if (value.bitLength() < 64) value.toLong() else if (value.signum() > 0) Long.MAX_VALUE else Long.MIN_VALUE
        is String -> if (value.isNotEmpty() && value.all { it in '0'..'9' } && (value == "0" || value[0] != '0')) {
            value.toBigInteger().let { if (it.bitLength() < 64) it.toLong() else Long.MAX_VALUE }
        } else null
        else -> null
    }
    if (number == null) {
        errors += "value_error"
        return null
    }
    if (number < minimum) {
        errors += "greater_than_equal"
        return null
    }
    return number
}

/** A strict Pydantic model, enough to report the same error types for the summary schemas. */
internal class StrictModel(private val fields: Map<String, Field>, private val required: Set<String>) {
    sealed interface Field {
        fun check(value: Any?, errors: MutableSet<String>)
    }

    class Text(private val min: Int, private val max: Int, private val nullable: Boolean = false) : Field {
        override fun check(value: Any?, errors: MutableSet<String>) {
            if (value == null && nullable) return
            if (value !is String) {
                errors += "string_type"
                return
            }
            val length = Py.len(value)
            if (length < min) errors += "string_too_short"
            if (length > max) errors += "string_too_long"
        }
    }

    class Choice(private val values: Set<String>) : Field {
        override fun check(value: Any?, errors: MutableSet<String>) {
            if (value !is String || value !in values) errors += "literal_error"
        }
    }

    class Ids(private val min: Int, private val max: Int, private val minimum: Long) : Field {
        override fun check(value: Any?, errors: MutableSet<String>) =
            list(value, min, max, errors) { identifier(it, errors, minimum) }
    }

    class Id(private val minimum: Long) : Field {
        override fun check(value: Any?, errors: MutableSet<String>) {
            identifier(value, errors, minimum)
        }
    }

    class Flags(private val max: Int) : Field {
        override fun check(value: Any?, errors: MutableSet<String>) =
            list(value, 0, max, errors) { if (it !is Boolean) errors += "bool_type" }
    }

    class Models(private val max: Int, private val model: StrictModel) : Field {
        override fun check(value: Any?, errors: MutableSet<String>) = list(value, 0, max, errors) { model.check(it, errors) }
    }

    fun check(value: Any?, errors: MutableSet<String>) {
        if (value !is Map<*, *>) {
            errors += "model_type"
            return
        }
        for (name in required) if (name !in value) errors += "missing"
        for ((key, item) in value) {
            val field = fields[key]
            if (field == null) errors += "extra_forbidden" else field.check(item, errors)
        }
    }

    /** `model_validate_json`; throws [SchemaException] with the error types, as `ValidationError.errors()` lists them. */
    fun validate(text: String): Map<*, *> {
        val data = try {
            SummaryJson.parse(text)
        } catch (_: JacksonException) {
            throw SchemaException(setOf("json_invalid"))
        }
        val errors = sortedSetOf<String>()
        check(data, errors)
        if (errors.isNotEmpty()) throw SchemaException(errors)
        return data as Map<*, *>
    }

    private companion object {
        fun list(value: Any?, min: Int, max: Int, errors: MutableSet<String>, item: (Any?) -> Unit) {
            if (value !is List<*>) {
                errors += "list_type"
                return
            }
            if (value.size > max) {
                errors += "too_long"
                return
            }
            val before = errors.size
            value.forEach(item)
            if (errors.size == before && value.size < min) errors += "too_short"
        }
    }
}

internal object Schemas {
    private val ids8 = StrictModel.Ids(1, 8, 1)
    private val optionalIds8 = StrictModel.Ids(0, 8, 1)

    val evidenceItem = StrictModel(
        mapOf(
            "topic" to StrictModel.Text(1, 160),
            "kind" to StrictModel.Choice(setOf("discussion", "proposal", "decision", "open_question", "task", "constraint")),
            "statement" to StrictModel.Text(1, 1000),
            "source_ids" to ids8,
            "owner" to StrictModel.Text(0, 120, nullable = true),
            "owner_ids" to optionalIds8,
            "deadline" to StrictModel.Text(0, 120, nullable = true),
            "deadline_ids" to optionalIds8,
        ),
        setOf("topic", "kind", "statement", "source_ids"),
    )
    val evidenceBatch = StrictModel(mapOf("items" to StrictModel.Models(64, evidenceItem)), setOf("items"))

    private val conflict = StrictModel(
        mapOf("id" to StrictModel.Id(0), "source_ids" to StrictModel.Ids(1, 3, 1)), setOf("id", "source_ids"),
    )
    private val gap = StrictModel(
        mapOf("topic" to StrictModel.Text(1, 120), "source_ids" to StrictModel.Ids(1, 3, 1)), setOf("topic", "source_ids"),
    )
    val compactReview = StrictModel(
        mapOf(
            "conflicts" to StrictModel.Models(8, conflict),
            "missing_topics" to StrictModel.Models(8, gap),
            "accepted" to StrictModel.Flags(128),
        ),
        setOf("conflicts", "missing_topics", "accepted"),
    )
}

/** A validated evidence item; owner and deadline may be cleared by [Grounding.validateEvidence]. */
data class EvidenceItem(
    val topic: String,
    val kind: String,
    val statement: String,
    val sourceIds: List<Long>,
    var owner: String?,
    var ownerIds: List<Long>,
    var deadline: String?,
    var deadlineIds: List<Long>,
) {
    /** `model_dump(exclude_none=True)`, optionally without the reference fields. */
    fun dump(withIds: Boolean = true): Map<String, Any?> = buildMap {
        put("topic", topic)
        put("kind", kind)
        put("statement", statement)
        if (withIds) put("source_ids", sourceIds)
        owner?.let { put("owner", it) }
        if (withIds) put("owner_ids", ownerIds)
        deadline?.let { put("deadline", it) }
        if (withIds) put("deadline_ids", deadlineIds)
    }

    companion object {
        fun from(data: Map<*, *>): EvidenceItem {
            fun ids(key: String) = (data[key] as List<*>?).orEmpty().map { identifier(it, mutableSetOf(), 1)!! }
            return EvidenceItem(
                data["topic"] as String, data["kind"] as String, data["statement"] as String, ids("source_ids"),
                data["owner"] as String?, ids("owner_ids"), data["deadline"] as String?, ids("deadline_ids"),
            )
        }
    }
}

typealias Sources = Map<Long, String>

/** Shared helpers from frontend/grounded_summary.py. */
object Grounding {
    const val STRUCTURED_TOKENS = 4096
    const val MAX_SOURCE_REFERENCES = 512

    internal val texts = promptTexts("source_processing_0_1")
    private val GROUNDING_RULES = texts.getValue("GROUNDING_RULES")
    internal val EXTRACT_SYSTEM = texts.getValue("EXTRACT_SYSTEM")

    fun json(value: Any?) = PyJson.dumps(value)

    /** Separate utterances so coverage cannot hide a short topic in a long excerpt. */
    fun sources(text: String): Sources {
        val result = LinkedHashMap<Long, String>()
        for (line in Py.splitLines(text, keepEnds = true)) for (part in splitText(line, 900)) result[result.size + 1L] = part
        return result
    }

    fun references(ids: List<Long>, source: Sources): List<String> {
        if (ids.size != ids.toSet().size || ids.any { it !in source }) throw SourceCheckException("Unknown source id")
        return ids.sorted().map { source.getValue(it) }
    }

    fun draftRules(source: String): String {
        val words = Py.split(source).size
        val limit = minOf(1200, maxOf(150, words))
        return GROUNDING_RULES + Py.format(texts.getValue("DRAFT_LIMIT_TEMPLATE"),
            mapOf("source_words" to words.toString(), "limit" to limit.toString()))
    }

    fun removeUnsupported(draft: String, claims: Collection<String>): String {
        val rejected = claims.toSet()
        return Py.strip(Py.splitLines(draft).joinToString("\n") { line ->
            val stripped = Py.strip(line)
            if (stripped.isEmpty()) "" else SentenceSplitter.split(stripped).filter { it !in rejected }.joinToString(" ")
        })
    }

    fun evidencePayload(source: Sources): String {
        val schema = SummaryJson.schema("EvidenceBatch")
        val ids = source.keys.sorted()
        for ((_, model) in SummaryJson.map(schema, "\$defs")) {
            val fields = SummaryJson.map(model, "properties")
            for (field in listOf("source_ids", "owner_ids", "deadline_ids")) {
                if (field in fields) SummaryJson.map(fields, field, "items")["enum"] = ids
            }
        }
        return json(linkedMapOf("source" to source, "response_schema" to schema))
    }

    fun validateEvidence(items: List<EvidenceItem>, source: Sources) {
        for (item in items) {
            references(item.sourceIds, source)
            for (name in listOf("owner", "deadline")) {
                val value = if (name == "owner") item.owner else item.deadline
                val ids = if (name == "owner") item.ownerIds else item.deadlineIds
                val quotes = references(ids, source)
                val clear = value != null &&
                    (value.isEmpty() || ids.isEmpty() || quotes.none { Py.casefold(value) in Py.casefold(it) })
                if (clear) {
                    if (name == "owner") { item.owner = null; item.ownerIds = emptyList() } else { item.deadline = null; item.deadlineIds = emptyList() }
                    no.nav.transkriberit.diagnostics.Diagnostics.event("llm.evidence_unassigned", "field" to name)
                } else if (value == null && ids.isNotEmpty()) {
                    if (name == "owner") item.ownerIds = emptyList() else item.deadlineIds = emptyList()
                }
            }
        }
    }
}

/** One grounded summary: bounded model calls, evidence extraction and drafting (the `Summary` class in Python). */
class Summary(
    val build: PromptBuilder,
    private val model: String?,
    private val call: ModelCall,
    count: TokenCounter?,
    private val maxTokens: Int?,
    val comprehensive: Boolean,
    private val limits: LlmLimits,
    private val maxCalls: Int = 128,
    val extraDraftRules: String = "",
) {
    val sizer = PromptSizer(model, count)
    var scale = 1.0
    private var calls = 0

    fun budget(output: Int? = null) = (limits.inputTokenBudget(output) * scale).toInt()

    fun invoke(system: String, user: String, options: CallOptions): String {
        calls += 1
        if (calls > maxCalls) throw TranscriptProcessingException("Referatet krever for mange kontrollkall med dette modelloppsettet.")
        val inputTokens = sizer.tokens(system, user)
        if (inputTokens > budget(options.maxTokens)) {
            throw TranscriptProcessingException("Kilde og kontrollinstruksjoner overskrider modellens tekstgrense.")
        }
        val started = System.nanoTime()
        val stage = options.responseSchema?.get("title") ?: "draft"
        fun fields() = arrayOf("stage" to stage, "input_tokens" to inputTokens, "max_tokens" to options.maxTokens,
            "call" to calls, "elapsed_s" to Math.round((System.nanoTime() - started) / 1e6) / 1000.0)
        val result = try {
            call.call(system, user, model, options)
        } catch (exception: IncompleteModelResponse) {
            no.nav.transkriberit.diagnostics.Diagnostics.event("llm.output_truncated", *fields())
            throw exception
        }
        no.nav.transkriberit.diagnostics.Diagnostics.event("llm.summary_call_completed", *fields())
        return result
    }

    /** Asks for JSON matching the payload's schema, checks it, and retries once with the reason. */
    @Suppress("UNCHECKED_CAST")
    internal fun structured(system: String, userPayload: String, schema: StrictModel, validate: (Map<*, *>) -> Unit,
                   maxTokens: Int = Grounding.STRUCTURED_TOKENS): Map<*, *> {
        var user = userPayload
        for (attempt in 0 until 2) {
            try {
                val payload = SummaryJson.parse(user) as Map<String, Any?>
                val text = invoke(system, user, CallOptions(maxTokens = maxTokens, raw = true, jsonMode = true,
                    responseSchema = payload["response_schema"] as Map<String, Any?>))
                val data = schema.validate(text)
                validate(data)
                return data
            } catch (exception: RuntimeException) {
                val reason = when (exception) {
                    is SourceCheckException -> exception.message.orEmpty()
                    is SchemaException -> "schema:" + exception.types.sorted().joinToString(",")
                    else -> throw exception
                }
                no.nav.transkriberit.diagnostics.Diagnostics.event("llm.evidence_check_retry", "attempt" to attempt + 1, "reason" to reason)
                val payload = LinkedHashMap(SummaryJson.parse(user) as Map<String, Any?>)
                payload["validation_feedback"] = Py.format(Grounding.texts.getValue("VALIDATION_FEEDBACK_TEMPLATE"), mapOf("reason" to reason))
                user = Grounding.json(payload)
            }
        }
        throw TranscriptProcessingException("Kunne ikke kontrollere modellens kildehenvisninger. Prøv igjen.")
    }

    fun groups(source: Sources, build: (Sources) -> Pair<String, String>, budget: Int,
               maxSources: Int = Grounding.MAX_SOURCE_REFERENCES): List<Sources> {
        var records = source.entries.map { it.key to it.value }
        val groups = mutableListOf<Sources>()
        fun part(items: List<Pair<Long, String>>): Sources = LinkedHashMap<Long, String>().apply { items.forEach { put(it.first, it.second) } }
        while (records.isNotEmpty()) {
            val candidate = records.take(maxSources)
            val size = sizer.tokens(build(part(candidate)))
            if (size <= budget) {
                groups += part(candidate)
                records = records.drop(candidate.size)
                continue
            }
            val overhead = sizer.tokens(build(emptyMap()))
            var length = maxOf(1, minOf(candidate.size - 1,
                (candidate.size.toDouble() * maxOf(1, budget - overhead) / maxOf(1, size - overhead) * 0.9).toInt()))
            while (sizer.tokens(build(part(records.take(length)))) > budget) {
                if (length == 1) throw TranscriptProcessingException("Kilde og kontrollinstruksjoner overskrider modellens tekstgrense.")
                length = maxOf(1, length / 2)
            }
            groups += part(records.take(length))
            records = records.drop(length)
        }
        return groups
    }

    fun extract(text: String, emit: Emit): List<EvidenceItem> {
        val source = Grounding.sources(text)
        val build = { part: Sources -> Grounding.EXTRACT_SYSTEM to Grounding.evidencePayload(part) }
        val parts = groups(source, build, budget(Grounding.STRUCTURED_TOKENS) - 256)
        val items = mutableListOf<EvidenceItem>()
        val pending = ArrayDeque(parts.map { it to 0 })
        var completed = 0
        while (pending.isNotEmpty()) {
            val (part, depth) = pending.removeFirst()
            emit(SummaryEvent.Progress("Henter kildegrunnlag ${completed + 1} av ${completed + pending.size + 1} …"))
            var batch: List<EvidenceItem> = emptyList()
            val (system, user) = build(part)
            try {
                structured(system, user, Schemas.evidenceBatch, { data ->
                    batch = (data["items"] as List<*>).map { EvidenceItem.from(it as Map<*, *>) }
                    Grounding.validateEvidence(batch, part)
                })
            } catch (exception: IncompleteModelResponse) {
                if (depth >= 8 || part.size < 2) throw exception
                val records = part.entries.toList()
                val middle = records.size / 2
                fun half(items: List<Map.Entry<Long, String>>): Sources = LinkedHashMap<Long, String>().apply { items.forEach { put(it.key, it.value) } }
                pending.addFirst(half(records.subList(middle, records.size)) to depth + 1)
                pending.addFirst(half(records.subList(0, middle)) to depth + 1)
                continue
            }
            items += batch
            completed += 1
        }
        return items
    }

    /** Prefers the original source over replacing it with even well-cited notes. */
    fun draft(source: String, items: List<EvidenceItem>, corrections: Map<String, Any?>?, previous: String?): String {
        val spans = Grounding.sources(source)
        val usedIds = items.flatMap { it.sourceIds + it.ownerIds + it.deadlineIds }.toSortedSet()
        val ledger = Grounding.json(linkedMapOf(
            "items" to items.map { it.dump() },
            "source_quotes" to usedIds.associateWith { spans[it] },
        ))
        val compact = Grounding.json(items.map { it.dump(withIds = false) })
        val repair = if (corrections != null) {
            Grounding.texts.getValue("REPAIR_PREFIX") + Grounding.json(linkedMapOf<String, Any?>("previous_draft" to previous) + corrections)
        } else ""
        for (content in listOf(source, Grounding.texts.getValue("LEDGER_PREFIX") + ledger, Grounding.texts.getValue("COMPACT_PREFIX") + compact)) {
            var (system, user) = build(content)
            system += Grounding.draftRules(source) + extraDraftRules
            if (!previous.isNullOrEmpty()) system += Grounding.texts.getValue("REPAIR_RULES")
            user += repair
            if (sizer.tokens(system, user) <= budget(maxTokens)) {
                val result = invoke(system, user, CallOptions(maxTokens = maxTokens))
                if (Py.strip(result).isNotEmpty()) return result
                throw TranscriptProcessingException("Modellen ga et tomt referat. Prøv igjen.")
            }
        }
        throw TranscriptProcessingException("Kildegrunnlaget er for stort til et kontrollert referat med dette modelloppsettet.")
    }
}
