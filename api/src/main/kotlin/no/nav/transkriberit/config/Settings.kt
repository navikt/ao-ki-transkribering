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
) {
    companion object {
        fun from(env: (String) -> String?): Settings {
            val llmBackend = (env("LLM_BACKEND") ?: "openai").lowercase()
            val defaultLlm = if (llmBackend == "ollama") "borealis-4b:latest" else "borealis-4b"
            return Settings(
                // A deployed app cannot disable employee authentication with a local flag.
                authRequired = !env("NAIS_CLUSTER_NAME").isNullOrEmpty() || env("AUTH_REQUIRED").equals("true", ignoreCase = true),
                introspectionEndpoint = env("NAIS_TOKEN_INTROSPECTION_ENDPOINT") ?: "",
                llmBackend = llmBackend,
                llmModel = env("LLM_MODELL") ?: env("OLLAMA_MODELL") ?: defaultLlm,
                transcriptionModel = env("TRANSKRIPSJON_MODELL") ?: "nb-whisper-large",
                transcriptionServiceUrl = env("TRANSKRIPSJON_SERVICE_URL") ?: "http://127.0.0.1:9000",
            )
        }
    }
}

@Configuration
class SettingsConfiguration {
    @Bean
    fun settings(environment: Environment) = Settings.from(environment::getProperty)
}
