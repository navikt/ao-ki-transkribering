package no.nav.transkriberit.config

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment

/** Runtime settings, read from the same environment variables and defaults as the Python API. */
data class Settings(
    val authRequired: Boolean,
    val introspectionEndpoint: String,
    val llmBackend: String,
    val llmModel: String,
    val transcriptionModel: String,
    val transcriptionServiceUrl: String,
    val aiProxyUrl: String,
    val aiProxyApiKey: String,
    val ollamaUrl: String,
    val modelApiIamAuth: Boolean,
    val modelApiAudience: String,
    val remoteDiarizationModel: String,
    val ecapaModel: String,
) {
    companion object {
        fun from(env: (String) -> String?): Settings {
            val llmBackend = (env("LLM_BACKEND") ?: "openai").lowercase()
            val defaultLlm = if (llmBackend == "ollama") "borealis-4b:latest" else "borealis-4b"
            val aiProxyUrl = env("AI_PROXY_URL") ?: env("TRANSKRIPSJON_SERVICE_URL") ?: "http://127.0.0.1:9000"
            return Settings(
                // A deployed app cannot disable employee authentication with a local flag.
                authRequired = !env("NAIS_CLUSTER_NAME").isNullOrEmpty() || env("AUTH_REQUIRED").equals("true", ignoreCase = true),
                introspectionEndpoint = env("NAIS_TOKEN_INTROSPECTION_ENDPOINT") ?: "",
                llmBackend = llmBackend,
                llmModel = env("LLM_MODELL") ?: env("OLLAMA_MODELL") ?: defaultLlm,
                transcriptionModel = env("TRANSKRIPSJON_MODELL") ?: "nb-whisper-large",
                transcriptionServiceUrl = env("TRANSKRIPSJON_SERVICE_URL") ?: aiProxyUrl,
                aiProxyUrl = aiProxyUrl,
                aiProxyApiKey = env("AI_PROXY_API_KEY") ?: "",
                ollamaUrl = env("OLLAMA_URL") ?: "http://localhost:11434",
                modelApiIamAuth = env("MODEL_API_IAM_AUTH").equals("true", ignoreCase = true),
                modelApiAudience = (env("MODEL_API_AUDIENCE") ?: aiProxyUrl).trimEnd('/'),
                remoteDiarizationModel = env("REMOTE_DIARIZATION_MODEL") ?: "",
                ecapaModel = env("ECAPA_MODELL") ?: "speechbrain/spkrec-ecapa-voxceleb",
            )
        }
    }
}

@Configuration
class SettingsConfiguration {
    @Bean
    fun settings(environment: Environment) = Settings.from(environment::getProperty)
}
