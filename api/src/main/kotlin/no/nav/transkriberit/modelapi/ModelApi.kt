package no.nav.transkriberit.modelapi

import no.nav.transkriberit.config.Settings
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.web.client.RestClient
import org.springframework.web.client.body
import java.net.http.HttpClient
import java.time.Duration

/** The OpenAI-compatible model API (LiteLLM in NAIS) or a local Ollama. */
fun interface ModelApi {
    /** IDs of the models the gateway exposes; throws when the API cannot answer. */
    fun models(): List<String>
}

class HttpModelApi(private val settings: Settings, private val auth: ModelApiAuth) : ModelApi {

    override fun models(): List<String> = if (settings.llmBackend == "ollama") ollamaModels() else openAiModels()

    private fun openAiModels(): List<String> {
        val url = settings.aiProxyUrl.trimEnd('/') + "/v1/models"
        val body = client(Duration.ofSeconds(10), Duration.ofSeconds(45)).get().uri(url)
            .headers { headers ->
                if (settings.aiProxyApiKey.isNotEmpty()) headers.setBearerAuth(settings.aiProxyApiKey)
                auth.headers(url).forEach(headers::set)
            }
            .retrieve().body<Map<String, Any?>>()
        return ids(body?.get("data")) { it["id"] }
    }

    private fun ollamaModels(): List<String> {
        val body = client(Duration.ofSeconds(5), Duration.ofSeconds(15)).get()
            .uri(settings.ollamaUrl.trimEnd('/') + "/api/tags")
            .retrieve().body<Map<String, Any?>>()
        return ids(body?.get("models")) { (it["name"] as? String)?.takeIf(String::isNotEmpty) ?: it["model"] }
    }

    private fun ids(items: Any?, id: (Map<*, *>) -> Any?): List<String> =
        (items as? List<*>).orEmpty().filterIsInstance<Map<*, *>>()
            .mapNotNull { (id(it) as? String)?.takeIf(String::isNotEmpty) }

    private fun client(connect: Duration, read: Duration) = RestClient.builder()
        .requestFactory(JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(connect).build()).apply {
            setReadTimeout(read)
        })
        .build()
}

@Configuration
class ModelApiConfiguration {
    @Bean
    fun modelApiAuth(settings: Settings) = ModelApiAuth(settings)

    @Bean
    fun modelApi(settings: Settings, auth: ModelApiAuth): ModelApi = HttpModelApi(settings, auth)
}
