package no.nav.transkriberit.modelapi

import com.google.auth.oauth2.GoogleCredentials
import com.google.auth.oauth2.IdTokenCredentials
import com.google.auth.oauth2.IdTokenProvider
import no.nav.transkriberit.config.Settings
import java.net.URI

/**
 * Adds a Cloud Run identity token when the model API is protected by IAM. It goes in
 * X-Serverless-Authorization so Authorization stays available for the LiteLLM API key.
 */
class ModelApiAuth(private val settings: Settings, private val tokens: (String) -> String = ::googleIdToken) {

    fun headers(url: String): Map<String, String> {
        if (!settings.modelApiIamAuth) return emptyMap()
        val target = URI(url)
        val audience = URI(settings.modelApiAudience)
        require(
            target.scheme == "https" && audience.scheme == "https" && !audience.host.isNullOrEmpty() &&
                target.rawAuthority == audience.rawAuthority && audience.rawPath.orEmpty() in setOf("", "/") &&
                audience.rawQuery == null && audience.rawFragment == null && audience.rawUserInfo == null,
        ) { "Cloud Run authentication requires HTTPS and a matching service audience" }
        return mapOf("X-Serverless-Authorization" to "Bearer ${tokens(settings.modelApiAudience)}")
    }
}

private val credentials = mutableMapOf<String, IdTokenCredentials>()

private fun googleIdToken(audience: String): String {
    val credential = synchronized(credentials) {
        credentials.getOrPut(audience) {
            IdTokenCredentials.newBuilder()
                .setIdTokenProvider(GoogleCredentials.getApplicationDefault() as IdTokenProvider)
                .setTargetAudience(audience)
                .build()
        }
    }
    synchronized(credential) {
        credential.refreshIfExpired()
        return credential.idToken?.tokenValue ?: error("Cloud Run identity token is unavailable")
    }
}
