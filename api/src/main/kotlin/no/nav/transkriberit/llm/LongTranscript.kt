package no.nav.transkriberit.llm

import no.nav.transkriberit.prompts.PromptDefinitions
import org.slf4j.LoggerFactory
import java.security.MessageDigest

/** What the summary engines report while they work; only [Done] carries text for the user. */
sealed interface SummaryEvent {
    data class Progress(val melding: String) : SummaryEvent
    data class Done(val tekst: String, val advarsler: List<String>? = null) : SummaryEvent

    fun toMap(): Map<String, Any?> = when (this) {
        is Progress -> mapOf("type" to "progress", "melding" to melding)
        is Done -> buildMap {
            put("type", "ferdig")
            put("tekst", tekst)
            advarsler?.let { put("advarsler", it) }
        }
    }
}

typealias PromptBuilder = (String) -> Pair<String, String>
typealias Emit = (SummaryEvent) -> Unit

@Suppress("UNCHECKED_CAST")
internal fun promptTexts(definition: String) = PromptDefinitions.load(definition)["texts"] as Map<String, String>

/** Request-local token counts; no meeting content is cached outside the job. */
class PromptSizer(private val model: String?, private var counter: TokenCounter?) {
    private val cache = HashMap<String, Int>()

    fun tokens(system: String, user: String): Int {
        val key = MessageDigest.getInstance("SHA-256").digest((system + "\u0000" + user).toByteArray())
            .joinToString("") { "%02x".format(it) }
        cache[key]?.let { return it }
        var value = counter?.count(system, user, model)
        if (value == null) {
            counter = null
            value = estimate(system, user)
        }
        if (value < 0) throw TranscriptProcessingException("Modellens tokentelling er ugyldig.")
        cache[key] = value
        return value
    }

    fun tokens(prompt: Pair<String, String>) = tokens(prompt.first, prompt.second)

    fun split(text: String, build: PromptBuilder, budget: Int): List<String> {
        if (tokens(build("")) >= budget - 8) throw TranscriptProcessingException("Modellens tekstgrense gir ikke plass til instruksjonene.")
        val parts = mutableListOf<String>()
        var remaining = text
        while (remaining.isNotEmpty()) {
            val size = tokens(build(remaining))
            if (size <= budget) {
                parts += remaining
                break
            }
            val overhead = tokens(build(""))
            val count = Py.len(remaining)
            var length = maxOf(1, minOf(count - 1, (count.toDouble() * (budget - overhead) / maxOf(1, size - overhead) * 0.9).toInt()))
            var prefix: String
            while (true) {
                prefix = Py.prefix(remaining, length)
                var boundary = Py.rfind(prefix, '\n', length / 2)
                if (boundary < 0) boundary = Py.rfind(prefix, ' ', length / 2)
                if (boundary >= 0) prefix = Py.prefix(prefix, boundary + 1)
                if (tokens(build(prefix)) <= budget) break
                if (length == 1) throw TranscriptProcessingException("Modellens tekstgrense gir ikke plass til kildeteksten.")
                length = maxOf(1, length / 2)
            }
            parts += prefix
            remaining = remaining.substring(prefix.length)
            if (parts.size >= 128) throw TranscriptProcessingException("Kildeteksten krever for mange modellkall med dette oppsettet.")
        }
        return parts
    }

    companion object {
        /** Two UTF-8 bytes per token, without loading a tokenizer in the API. */
        fun estimate(system: String, user: String) = (Py.utf8Length(system) + Py.utf8Length(user) + 1) / 2
    }
}

/** Splits [text] into parts of at most [byteLimit] UTF-8 bytes, preferring line and then word boundaries. */
fun splitText(text: String, byteLimit: Int): List<String> {
    if (byteLimit < 4) throw TranscriptProcessingException("Modellens tekstgrense gir ikke plass til innhold.")
    val parts = mutableListOf<String>()
    var remaining = text
    while (Py.utf8Length(remaining) > byteLimit) {
        // The longest whole-character prefix within the limit, like decoding a byte prefix with errors=ignore.
        var end = 0
        var bytes = 0
        while (end < remaining.length) {
            val cp = remaining.codePointAt(end)
            val size = Py.utf8Length(String(Character.toChars(cp)))
            if (bytes + size > byteLimit) break
            bytes += size
            end += Character.charCount(cp)
        }
        var prefix = remaining.substring(0, end)
        val half = Py.len(prefix) / 2
        var boundary = Py.rfind(prefix, '\n', half)
        if (boundary < 0) boundary = Py.rfind(prefix, ' ', half)
        if (boundary >= 0) prefix = Py.prefix(prefix, boundary + 1)
        parts += prefix
        remaining = remaining.substring(prefix.length)
    }
    if (remaining.isNotEmpty()) parts += remaining
    return parts
}

/** Bounds model requests while processing every part of a long transcript (frontend/long_transcript.py). */
class LongTranscript(private val limits: LlmLimits) {
    private val log = LoggerFactory.getLogger(LongTranscript::class.java)

    private fun prepare(text: String, build: PromptBuilder, model: String?, call: ModelCall, budget: Int, sizer: PromptSizer, emit: Emit): String {
        var current = text
        var noteTokens = minOf(2048, maxOf(64, budget / 4))
        val overhead = sizer.tokens(build(""))
        if (overhead + 128 > budget) {
            throw TranscriptProcessingException("Modellens tekstgrense gir ikke plass til instruksjonene. Modelloppsettet må kontrolleres.")
        }
        for (level in 0 until 12) {
            if (sizer.tokens(build(current)) <= budget) return current
            val noteBudget = minOf(budget, limits.inputTokenBudget(noteTokens))
            val parts = sizer.split(current, { part -> NOTES_SYSTEM to NOTES_PREFIX + part }, noteBudget)
            log.info("LLM section processing level={} parts={} input_chars={}", level + 1, parts.size, Py.len(current))
            val notes = parts.mapIndexed { i, part ->
                emit(SummaryEvent.Progress("Behandler del ${i + 1} av ${parts.size} …"))
                val note = call.call(NOTES_SYSTEM, NOTES_PREFIX + part, model, CallOptions(maxTokens = noteTokens))
                if (Py.strip(note).isEmpty()) {
                    throw TranscriptProcessingException("Modellen ga et tomt svar ved behandling av en møtedel. Prøv igjen.")
                }
                "Del ${i + 1}:\n$note"
            }
            val reduced = notes.joinToString("\n\n")
            if (Py.utf8Length(reduced) >= Py.utf8Length(current)) {
                if (noteTokens <= 64) break
                noteTokens = maxOf(64, noteTokens / 2)
            } else {
                current = reduced
            }
        }
        throw TranscriptProcessingException("Modellen klarte ikke å sammenstille møtedelene. Prøv igjen.")
    }

    /** Reports progress and the final output through [emit]; intermediate notes never reach the user. */
    fun generate(
        text: String, build: PromptBuilder, model: String?, call: ModelCall, maxTokens: Int?, count: TokenCounter?,
        contextTokens: Int? = null, emit: Emit,
    ) {
        var budget = if (contextTokens != null) contextTokens - (maxTokens ?: 512) - 512 else limits.inputTokenBudget(maxTokens)
        val sizer = PromptSizer(model, count)
        for (attempt in 0 until 4) {
            try {
                val prepared = prepare(text, build, model, call, budget, sizer, emit)
                if (prepared != text) emit(SummaryEvent.Progress("Sammenstiller hele møtet …"))
                val (system, user) = build(prepared)
                val result = call.call(system, user, model, CallOptions(maxTokens = maxTokens))
                if (Py.strip(result).isEmpty()) throw TranscriptProcessingException("Modellen ga et tomt svar. Prøv igjen.")
                val warnings = if (contextTokens != null && prepared != text) {
                    listOf("Kildeteksten oversteg promptens kontekst. Møtet ble behandlet i flere steg, ikke ett steg.")
                } else null
                emit(SummaryEvent.Done(result, warnings))
                return
            } catch (exception: org.springframework.web.client.RestClientResponseException) {
                if (!isContextError(exception)) throw exception
                if (attempt == 3) {
                    throw TranscriptProcessingException("Modellens tekstgrense avviker fra oppsettet. Automatisk oppdeling lyktes ikke.")
                }
                budget /= 2
                log.warn("LLM context retry attempt={} input_budget={}", attempt + 1, budget)
                emit(SummaryEvent.Progress("Tilpasser møtedelene til modellen …"))
            }
        }
    }

    private companion object {
        val NOTES_SYSTEM = promptTexts("source_processing_0_1").getValue("NOTES_SYSTEM")
        val NOTES_PREFIX = promptTexts("source_processing_0_1").getValue("NOTES_PREFIX")
    }
}
