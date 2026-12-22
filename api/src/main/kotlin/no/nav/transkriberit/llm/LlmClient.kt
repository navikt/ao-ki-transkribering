package no.nav.transkriberit.llm

import no.nav.transkriberit.config.Settings
import no.nav.transkriberit.diagnostics.Diagnostics
import no.nav.transkriberit.metrics.Metrics
import no.nav.transkriberit.modelapi.ModelApiAuth
import no.nav.transkriberit.observability.LlmObservability
import org.springframework.http.MediaType
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.stereotype.Component
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientResponseException
import org.springframework.web.client.body
import tools.jackson.core.JacksonException
import tools.jackson.databind.json.JsonMapper
import java.net.http.HttpClient
import java.time.Duration

/** A failure the user may see as is: its message is safe and in Norwegian. */
open class TranscriptProcessingException(message: String) : RuntimeException(message)

open class ModelResponseException(message: String) : RuntimeException(message)

class IncompleteModelResponse(message: String) : ModelResponseException(message)

class RefusedModelResponse(message: String) : ModelResponseException(message)

/** Keyword arguments of one model call; [toMap] gives the ones actually passed, as the golden fixtures record them. */
data class CallOptions(
    val maxTokens: Int? = null,
    val raw: Boolean = false,
    val jsonMode: Boolean = false,
    val responseSchema: Map<String, Any?>? = null,
    val generation: Map<String, Any?>? = null,
) {
    fun toMap(): Map<String, Any?> = buildMap {
        maxTokens?.let { put("max_tokens", it) }
        if (raw) put("raw", true)
        if (jsonMode) put("json_mode", true)
        responseSchema?.let { put("response_schema", it) }
        generation?.let { put("generation", it) }
    }
}

fun interface ModelCall {
    fun call(system: String, user: String, model: String?, options: CallOptions): String
}

/** Exact input tokens for a prompt, or null when the model API cannot count them. */
fun interface TokenCounter {
    fun count(system: String, user: String, model: String?): Int?
}

/** Context sizes from LLM_CONTEXT_TOKENS and LLM_MAX_TOKENS, as `_OPTIONS` in llm_proxy_client.py. */
data class LlmLimits(val backend: String, val numCtx: Int, val numPredict: Int) {
    /** Reserves output and chat-template space inside the deployed context window. */
    fun inputTokenBudget(maxTokens: Int? = null): Int {
        val output = maxOf(maxTokens ?: numPredict, if (backend == "ollama") 600 else 512)
        return numCtx - output - 512
    }

    companion object {
        fun from(settings: Settings) = LlmLimits(settings.llmBackend, settings.llmContextTokens, settings.llmMaxTokens)
    }
}

fun isContextError(exception: Throwable): Boolean {
    if (exception !is RestClientResponseException || exception.statusCode.value() != 400) return false
    val body = exception.responseBodyAsString.lowercase()
    return listOf("contextwindowexceeded", "context_length_exceeded", "maximum context length").any { it in body }
}

internal fun truthy(value: Any?): Boolean = when (value) {
    null -> false
    is Boolean -> value
    is String -> value.isNotEmpty()
    is Number -> value.toDouble() != 0.0
    is Collection<*> -> value.isNotEmpty()
    is Map<*, *> -> value.isNotEmpty()
    else -> true
}

/** Model calls for summaries: the OpenAI-compatible gateway, or Ollama locally (shared/services/llm_proxy_client.py). */
@Component
class LlmClient(
    private val settings: Settings, private val auth: ModelApiAuth, private val metrics: Metrics,
    private val observability: LlmObservability,
) : ModelCall, TokenCounter {
    private val mapper = JsonMapper.builder().build()
    private val generate = client(Duration.ofSeconds(10), Duration.ofSeconds(300))
    private val counting = client(Duration.ofSeconds(5), Duration.ofSeconds(20))
    private val chatUrl get() = settings.aiProxyUrl.trimEnd('/') + "/v1/chat/completions"

    override fun call(system: String, user: String, model: String?, options: CallOptions): String =
        observability.track("llm_call", model = model ?: settings.llmModel) {
            metrics.track("llm_generate") {
                if (settings.llmBackend == "ollama") ollama(system, user, model ?: settings.llmModel, options) else openAi(system, user, model, options)
            }
        }

    private fun payload(system: String, user: String, model: String?, maxTokens: Int?, generation: Map<String, Any?>?) =
        linkedMapOf<String, Any?>(
            "model" to (model ?: settings.llmModel),
            "stream" to false,
            "messages" to listOf(mapOf("role" to "system", "content" to system), mapOf("role" to "user", "content" to user)),
            "temperature" to 0.25,
            "max_tokens" to (maxTokens ?: settings.llmMaxTokens),
        ).apply {
            generation.orEmpty().filterKeys { it == "temperature" || it == "top_p" }.forEach { (key, value) -> put(key, value) }
            generation?.get("repeat_penalty")?.let { put("extra_body", mapOf("repeat_penalty" to it)) }
        }

    private fun post(client: RestClient, body: Map<String, Any?>): Map<*, *> {
        val url = chatUrl
        val text = client.post().uri(url).contentType(MediaType.APPLICATION_JSON)
            .headers { headers ->
                if (settings.aiProxyApiKey.isNotEmpty()) headers.setBearerAuth(settings.aiProxyApiKey)
                auth.headers(url).forEach(headers::set)
            }
            .body(mapper.writeValueAsString(body)).retrieve().body<String>().orEmpty()
        return mapper.readValue(text, Map::class.java)
    }

    private fun openAi(system: String, user: String, model: String?, options: CallOptions): String {
        val body = payload(system, user, model, options.maxTokens, options.generation)
        if (options.jsonMode) {
            body["response_format"] = options.responseSchema?.let { schema ->
                mapOf("type" to "json_schema", "json_schema" to mapOf(
                    "name" to "transkriberit_" + schema["title"], "strict" to true, "schema" to schema,
                ))
            } ?: mapOf("type" to "json_object")
            body["temperature"] = 0
        }
        val data = post(generate, body)
        observability.recordUsage(data["usage"])
        if (truthy(data["error"])) throw ModelResponseException("Modelltjenesten rapporterte en feil. Prøv igjen.")
        val choices = (data["choices"] as? List<*>).orEmpty().map { it as Map<*, *> }
        if (choices.any { it["finish_reason"] == "content_filter" || truthy((it["message"] as? Map<*, *>)?.get("refusal")) }) {
            throw RefusedModelResponse("Modellen avviste forespørselen. Ingen referattekst vises.")
        }
        if (choices.any { it["finish_reason"] == "length" }) {
            throw IncompleteModelResponse("Modellen nådde svargrensen før svaret var ferdig.")
        }
        val text = text(choices.firstOrNull()?.get("message"))
        return if (options.raw) text else Normalization.toBokmal(text)
    }

    private fun text(message: Any?): String = when (val content = (message as? Map<*, *>)?.get("content")) {
        is String -> content
        is List<*> -> content.filterIsInstance<Map<*, *>>().joinToString("") { it["text"] as? String ?: "" }
        else -> ""
    }

    private fun ollama(system: String, user: String, model: String, options: CallOptions): String {
        val ollamaOptions = linkedMapOf<String, Any?>()
        if (options.generation == null) {
            ollamaOptions.putAll(mapOf("temperature" to 0.25, "num_ctx" to settings.llmContextTokens, "repeat_penalty" to 1.3, "num_predict" to 600))
        }
        options.maxTokens?.let { ollamaOptions["num_predict"] = it }
        options.generation.orEmpty().filterKeys { it in setOf("temperature", "top_p", "num_ctx", "repeat_penalty") }
            .forEach { (key, value) -> ollamaOptions[key] = value }
        if (options.jsonMode) ollamaOptions["temperature"] = 0
        val body = linkedMapOf<String, Any?>("model" to model, "system" to system, "prompt" to user, "stream" to true, "think" to false)
        if (options.jsonMode) body["format"] = options.responseSchema ?: "json"
        body["options"] = ollamaOptions
        val lines = generate.post().uri(settings.ollamaUrl.trimEnd('/') + "/api/generate").contentType(MediaType.APPLICATION_JSON)
            .body(mapper.writeValueAsString(body)).retrieve().body<String>().orEmpty().lines()
        val parts = StringBuilder()
        for (line in lines) {
            if (line.isEmpty()) continue
            val chunk = try {
                mapper.readValue(line, Map::class.java)
            } catch (_: JacksonException) {
                continue
            }
            if (truthy(chunk["error"])) throw ModelResponseException("Modelltjenesten rapporterte en feil. Prøv igjen.")
            if (chunk["done_reason"] == "content_filter" || truthy(chunk["refusal"])) {
                throw RefusedModelResponse("Modellen avviste forespørselen. Ingen referattekst vises.")
            }
            parts.append(chunk["response"] as? String ?: "")
            if (truthy(chunk["done"])) {
                if (chunk["done_reason"] == "length") throw IncompleteModelResponse("Modellen nådde svargrensen før svaret var ferdig.")
                return if (options.raw) parts.toString() else Normalization.toBokmal(parts.toString())
            }
        }
        throw IncompleteModelResponse("Svaret fra modellen ble avbrutt. Prøv igjen.")
    }

    override fun count(system: String, user: String, model: String?): Int? {
        if (settings.llmBackend != "openai" || (model ?: settings.llmModel) !in setOf("borealis-12b", "borealis-4b")) return null
        return metrics.track("token_count") { state ->
            countTokens(system, user, model).also { if (it == null) state.outcome = "unavailable" }
        }
    }

    private fun countTokens(system: String, user: String, model: String?): Int? {
        val body = payload(system, user, model, 1, null)
        body["extra_body"] = mapOf("transkriberit_count_tokens" to true)
        return try {
            val data = post(counting, body)
            val choices = data["choices"] as? List<*>
            val reply = mapper.readValue(text((choices?.firstOrNull() as? Map<*, *>)?.get("message")), Map::class.java)
            val tokens = reply["input_tokens"]
            if (reply["type"] != "token_count" || (tokens !is Int && tokens !is Long) || (tokens as Number).toLong() < 1) {
                throw IllegalArgumentException("Invalid token counter response")
            }
            tokens.toInt()
        } catch (exception: RestClientResponseException) {
            val status = exception.statusCode.value()
            if (status !in UNAVAILABLE) throw exception
            Diagnostics.event("llm.token_count_unavailable", "status" to status)
            null
        } catch (_: ResourceAccessException) {
            Diagnostics.event("llm.token_count_unavailable")
            null
        } catch (_: JacksonException) {
            Diagnostics.event("llm.token_count_unavailable")
            null
        } catch (_: IllegalArgumentException) {
            Diagnostics.event("llm.token_count_unavailable")
            null
        } catch (_: ClassCastException) {
            Diagnostics.event("llm.token_count_unavailable")
            null
        }
    }

    private fun client(connect: Duration, read: Duration) = RestClient.builder()
        .requestFactory(JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(connect).build()).apply {
            setReadTimeout(read)
        })
        .build()

    private companion object {
        val UNAVAILABLE = setOf(400, 403, 404, 429, 501, 502, 503, 504)
    }
}
