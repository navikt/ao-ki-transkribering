package no.nav.transkriberit.auth

import no.nav.transkriberit.config.Settings
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.MediaType
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.web.client.RestClient
import java.net.http.HttpClient
import java.time.Duration

/** Returns the introspection claims for a token; throws when the token service cannot answer. */
fun interface TokenIntrospector {
    fun introspect(token: String): Claims
}

/** Validates Entra ID tokens through the NAIS token service (Texas). */
class TexasIntrospector(endpoint: String) : TokenIntrospector {
    private val client = RestClient.builder()
        .baseUrl(endpoint)
        .requestFactory(JdkClientHttpRequestFactory(
            HttpClient.newBuilder().connectTimeout(TIMEOUT).build(),
        ).apply { setReadTimeout(TIMEOUT) })
        .build()

    override fun introspect(token: String): Claims = client.post()
        .contentType(MediaType.APPLICATION_JSON)
        .body(mapOf("identity_provider" to "entra_id", "token" to token))
        .retrieve()
        .body(object : ParameterizedTypeReference<Map<String, Any?>>() {})
        ?: error("Empty introspection response")

    private companion object {
        val TIMEOUT: Duration = Duration.ofSeconds(3)
    }
}

@Configuration
class TokenIntrospectorConfiguration {
    @Bean
    fun tokenIntrospector(settings: Settings): TokenIntrospector {
        check(!settings.authRequired || settings.introspectionEndpoint.isNotBlank()) {
            "NAIS token introspection must be configured when authentication is required"
        }
        return TexasIntrospector(settings.introspectionEndpoint)
    }
}
