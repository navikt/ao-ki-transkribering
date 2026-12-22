package no.nav.transkriberit.llm

import no.nav.transkriberit.config.ModelSelection
import no.nav.transkriberit.config.Settings
import no.nav.transkriberit.prompts.Action
import no.nav.transkriberit.prompts.PromptCatalog
import no.nav.transkriberit.prompts.SummaryScenario
import no.nav.transkriberit.web.ApiException
import org.springframework.http.HttpStatus
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestClientResponseException
import tools.jackson.core.JacksonException
import java.math.BigDecimal
import java.math.BigInteger
import java.net.SocketTimeoutException
import java.net.http.HttpTimeoutException
import java.security.MessageDigest

/** Request-scoped experiments; released prompt definitions stay unchanged (`SummaryOverrides`). */
data class SummaryOverrides(
    val systemPrompt: String? = null,
    val userPrompt: String? = null,
    val temperature: Double? = null,
    val topP: Double? = null,
    val repeatPenalty: Double? = null,
    val maxTokens: Int? = null,
) {
    fun toMap(): Map<String, Any?> = linkedMapOf(
        "system_prompt" to systemPrompt, "user_prompt" to userPrompt, "temperature" to temperature,
        "top_p" to topP, "repeat_penalty" to repeatPenalty, "max_tokens" to maxTokens,
    )
}

/** The summary request body (`LlmForesporsel`). */
data class SummaryRequest(
    val transkripsjon: String,
    val modell: String? = null,
    val scenario: String? = null,
    val instruksjoner: String? = null,
    val overrides: SummaryOverrides? = null,
) {
    fun toMap(): Map<String, Any?> = linkedMapOf(
        "transkripsjon" to transkripsjon, "modell" to modell, "scenario" to scenario,
        "instruksjoner" to instruksjoner, "overrides" to overrides?.toMap(),
    )
}

private const val TOO_LONG = "Modellens tekstgrense avviker fra oppsettet. Automatisk oppdeling lyktes ikke."
private val PROFILE_ACTIONS = setOf("referat", "rullerende_referat")

/** Request-to-prompt rules and error mapping for the summary API, without I/O (frontend/summary_logic.py). */
@org.springframework.stereotype.Component
class SummaryLogic(private val catalog: PromptCatalog, private val settings: Settings) {
    private val fragments = promptTexts("meeting_fragments_0_1")

    /** Validates like Pydantic; every failure is a 422, as FastAPI answers. */
    fun parse(body: String): SummaryRequest {
        fun invalid(): Nothing = throw ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "Invalid request")
        val data = try {
            SummaryJson.parse(body)
        } catch (_: JacksonException) {
            invalid()
        } as? Map<*, *> ?: invalid()

        fun text(value: Any?, min: Int = 0, max: Int = Int.MAX_VALUE): String? {
            if (value == null) return null
            if (value !is String || Py.len(value) < min || Py.len(value) > max) invalid()
            return value
        }

        fun number(value: Any?, valid: (Double) -> Boolean): Double? {
            if (value == null) return null
            val number = when (value) {
                is Int, is Long, is BigInteger -> (value as Number).toDouble()
                is Double -> value
                is BigDecimal -> value.toDouble()
                else -> invalid()
            }
            if (!number.isFinite() || !valid(number)) invalid()
            return number
        }

        val transkripsjon = data["transkripsjon"] as? String ?: invalid()
        val modell = text(data["modell"])
        if (modell != null) {
            try {
                ModelSelection.resolve(modell, ModelSelection.summaryModels(settings.llmBackend, settings.llmModel))
            } catch (_: IllegalArgumentException) {
                invalid()
            }
        }
        val overrides = data["overrides"]?.let { raw ->
            if (raw !is Map<*, *>) invalid()
            val names = setOf("system_prompt", "user_prompt", "temperature", "top_p", "repeat_penalty", "max_tokens")
            if (raw.keys.any { it !in names }) invalid()
            val maxTokens = when (val value = raw["max_tokens"]) {
                null -> null
                is Int -> value.takeIf { it in 128..8192 } ?: invalid()
                else -> invalid()
            }
            SummaryOverrides(
                systemPrompt = text(raw["system_prompt"], 1, 12000),
                userPrompt = text(raw["user_prompt"], 1, 18000),
                temperature = number(raw["temperature"]) { it in 0.0..2.0 },
                topP = number(raw["top_p"]) { it > 0 && it <= 1 },
                repeatPenalty = number(raw["repeat_penalty"]) { it in 1.0..2.0 },
                maxTokens = maxTokens,
            ).also {
                if ((it.systemPrompt == null) != (it.userPrompt == null)) invalid()
                if (it.systemPrompt != null && Py.strip(it.systemPrompt).isEmpty()) invalid()
                if (it.userPrompt != null && it.userPrompt.split("{transkripsjon}").size != 2) invalid()
                if (it.toMap().values.all { value -> value == null }) invalid()
            }
        }
        return SummaryRequest(transkripsjon, modell, text(data["scenario"]), text(data["instruksjoner"], max = 4000), overrides)
    }

    fun action(id: String): Action =
        catalog.actions[id] ?: throw ApiException(HttpStatus.NOT_FOUND, "Ukjent LLM-handling: $id")

    /** Identifies a job request; overrides are left out when absent so older fingerprints stay valid. */
    fun fingerprint(action: Action, request: SummaryRequest): String {
        val input = request.toMap().toMutableMap()
        if (request.overrides == null) input.remove("overrides")
        val json = PyJson.dumps(listOf(action.id, input), compact = false, sortKeys = true)
        return sha256(json)
    }

    private fun scenario(request: SummaryRequest): SummaryScenario = catalog.scenario(request.scenario)
        ?: throw ApiException(HttpStatus.BAD_REQUEST, "Ukjent referat-scenario: ${request.scenario}")

    private fun summaryPrompt(request: SummaryRequest, rolling: Boolean): Triple<String, String, String> {
        val scenario = scenario(request)
        val text = request.transkripsjon
        val profile = scenario.profile
        if (profile != null) {
            if (!request.instruksjoner.isNullOrEmpty()) {
                throw ApiException(HttpStatus.BAD_REQUEST, "Versjonerte prompter kan ikke endres med egne instruksjoner")
            }
            val overrides = request.overrides
            if (overrides?.systemPrompt != null) {
                return Triple(overrides.systemPrompt, overrides.userPrompt!!.replace("{transkripsjon}", text), scenario.id)
            }
            return Triple(scenario.systemPrompt, userPrompt(scenario.userPromptTemplate, text), scenario.id)
        }
        if (scenario.id == PromptCatalog.CUSTOM) {
            val instructions = Py.strip(request.instruksjoner ?: "")
            if (instructions.isEmpty()) throw ApiException(HttpStatus.BAD_REQUEST, "Egne referat-instruksjoner mangler")
            var user = Py.format(fragments.getValue("CUSTOM_USER_TEMPLATE"), mapOf("instruksjoner" to instructions, "transkripsjon" to text))
            if (rolling) user += fragments.getValue("LIVE_SUFFIX")
            return Triple(scenario.systemPrompt + fragments.getValue("CUSTOM_SYSTEM_SUFFIX"), user, scenario.id)
        }
        if (!request.instruksjoner.isNullOrEmpty()) {
            throw ApiException(HttpStatus.BAD_REQUEST, "Egne instruksjoner krever egendefinert referat-mal")
        }
        val user = userPrompt(scenario.userPromptTemplate, text) + if (rolling) fragments.getValue("LIVE_SUFFIX") else ""
        return Triple(scenario.systemPrompt, user, scenario.id)
    }

    private fun userPrompt(template: String, text: String) = Py.format(template, mapOf("transkripsjon" to text))

    /** The system prompt, user prompt and scenario ID for [action]; throws 400 for invalid combinations. */
    fun prompt(action: Action, request: SummaryRequest): Triple<String, String, String?> {
        if (request.overrides != null) {
            val scenario = catalog.scenario(request.scenario)
            if (action.id !in PROFILE_ACTIONS || scenario?.profile == null) {
                throw ApiException(HttpStatus.BAD_REQUEST, "Avanserte innstillinger krever en versjonert tekstmal")
            }
        }
        if (action.id in PROFILE_ACTIONS) return summaryPrompt(request, rolling = action.id == "rullerende_referat")
        if (action.id == "sammendrag") return Triple(action.systemPrompt, userPrompt(action.userPromptTemplate, request.transkripsjon), null)
        // Every fixed action normalises its input and output.
        return Triple(action.systemPrompt, userPrompt(action.userPromptTemplate, Normalization.toBokmal(request.transkripsjon)), null)
    }

    private fun outputLimit(action: Action, request: SummaryRequest): Int? =
        if (action.id in PROFILE_ACTIONS) catalog.scenario(request.scenario)?.profile?.maxTokens else null

    fun metadata(action: Action, request: SummaryRequest): Map<String, Any?> {
        if (action.id !in PROFILE_ACTIONS) return emptyMap()
        val profile = catalog.scenario(request.scenario)?.profile ?: return emptyMap()
        val metadata = LinkedHashMap<String, Any?>(profile.metadata())
        val options = request.overrides
        if (options != null) {
            val (system, user) = prompt(action, request.copy(transkripsjon = ""))
            metadata["title"] = "Egendefinert · " + profile.title
            metadata["custom"] = true
            metadata["definition_sha256"] = sha256(system + "\u0000" + user)
            val parameters = linkedMapOf<String, Any?>(
                "temperature" to (options.temperature ?: profile.temperature),
                "top_p" to (options.topP ?: profile.topP),
                "max_tokens" to (options.maxTokens ?: profile.maxTokens),
                "context_tokens" to profile.numCtx,
            )
            (options.repeatPenalty ?: profile.repeatPenalty)?.let { parameters["repeat_penalty"] = it }
            metadata["parameters"] = parameters
        }
        return mapOf("prompt" to metadata)
    }

    /** Runs the engine for [action] and reports progress and the result through [emit] (`_handling_events`). */
    fun events(action: Action, request: SummaryRequest, client: ModelCall, count: TokenCounter?, limits: LlmLimits, emit: Emit) {
        val build: PromptBuilder = { text -> prompt(action, request.copy(transkripsjon = text)).let { it.first to it.second } }
        val profile = if (action.id in PROFILE_ACTIONS) catalog.scenario(request.scenario)?.profile else null
        if (profile != null) {
            val options = request.overrides
            val generation = linkedMapOf<String, Any?>("temperature" to profile.temperature, "top_p" to profile.topP, "num_ctx" to profile.numCtx)
            profile.repeatPenalty?.let { generation["repeat_penalty"] = it }
            options?.temperature?.let { generation["temperature"] = it }
            options?.topP?.let { generation["top_p"] = it }
            options?.repeatPenalty?.let { generation["repeat_penalty"] = it }
            val call = ModelCall { system, user, model, callOptions ->
                client.call(system, user, model, callOptions.copy(raw = true, generation = generation))
            }
            LongTranscript(limits).generate(request.transkripsjon, build, request.modell, call,
                options?.maxTokens ?: profile.maxTokens, count, contextTokens = profile.numCtx, emit = emit)
            return
        }
        if (action.id in PROFILE_ACTIONS || action.id == "sammendrag") {
            CompactSummary(limits).generate(request.transkripsjon, build, request.modell, client, count,
                outputLimit(action, request), comprehensive = action.id != "sammendrag", emit = emit)
            return
        }
        LongTranscript(limits).generate(request.transkripsjon, build, request.modell, client, null, count, emit = emit)
    }

    /** Whether the final text is normalised; versioned prompts keep the model's words. */
    fun normalisesOutput(action: Action, request: SummaryRequest) = metadata(action, request).isEmpty()

    companion object {
        fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

        private fun unavailable(exception: RestClientResponseException): Boolean {
            if (exception.statusCode.value() in setOf(404, 429, 503)) return true
            val text = exception.responseBodyAsString.lowercase()
            return "no deployments available" in text || "does not exist" in text
        }

        /** A message that is safe to show for a failed job (`_job_error`). */
        fun jobError(exception: Throwable): String = when (exception) {
            is RestClientResponseException -> when {
                isContextError(exception) -> TOO_LONG
                unavailable(exception) -> "AI-modellen er ikke tilgjengelig nå"
                else -> "AI-proxy svarte med feil: ${exception.statusCode.value()}"
            }
            is ResourceAccessException ->
                if (generateSequence(exception as Throwable) { it.cause }.any { it is HttpTimeoutException || it is SocketTimeoutException }) {
                    "Modellen brukte for lang tid. Prøv igjen."
                } else "Kan ikke nå AI-proxyen. Prøv igjen."
            is TranscriptProcessingException, is ModelResponseException -> exception.message.orEmpty()
            else -> "Genereringen feilet. Prøv igjen."
        }
    }
}
