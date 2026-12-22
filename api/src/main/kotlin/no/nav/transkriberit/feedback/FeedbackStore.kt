package no.nav.transkriberit.feedback

import com.google.auth.oauth2.GoogleCredentials
import no.nav.transkriberit.config.Settings
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.RestClient
import org.springframework.web.client.body
import tools.jackson.databind.json.JsonMapper
import java.net.http.HttpClient
import java.time.Duration
import java.util.UUID

/** Thrown when the case ID is taken by a package with different content. */
class FeedbackConflictException : RuntimeException()

fun interface FeedbackStore {
    /** Creates `cases/{caseId}.json` once; a retry with the same [fingerprint] succeeds. */
    fun save(caseId: String, payload: String, fingerprint: String)
}

/**
 * Cloud Storage through its JSON API, with the pod's workload identity. `ifGenerationMatch=0` makes the
 * write atomic and retries idempotent, like `if_generation_match=0` in frontend/feedback.py.
 */
class GcsFeedbackStore(
    private val bucket: String,
    private val baseUrl: String = "https://storage.googleapis.com",
    private val token: () -> String = ::storageToken,
) : FeedbackStore {
    private val json = JsonMapper.builder().build()

    override fun save(caseId: String, payload: String, fingerprint: String) {
        val name = "cases/$caseId.json"
        val boundary = UUID.randomUUID().toString()
        val metadata = json.writeValueAsString(mapOf(
            "name" to name, "contentType" to "application/json",
            "metadata" to mapOf("fingerprint" to fingerprint, "schema_version" to "1"),
        ))
        val body = "--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$metadata\r\n" +
            "--$boundary\r\nContent-Type: application/json\r\n\r\n$payload\r\n--$boundary--\r\n"
        try {
            client(Duration.ofSeconds(20)).post()
                .uri("$baseUrl/upload/storage/v1/b/{bucket}/o?uploadType=multipart&ifGenerationMatch=0", bucket)
                .headers { it.setBearerAuth(token()) }
                .contentType(MediaType.parseMediaType("multipart/related; boundary=$boundary"))
                .body(body.toByteArray(Charsets.UTF_8))
                .retrieve().toBodilessEntity()
        } catch (exception: HttpClientErrorException) {
            if (exception.statusCode != HttpStatusCode.valueOf(412)) throw exception
            val existing = client(Duration.ofSeconds(10)).get()
                .uri("$baseUrl/storage/v1/b/{bucket}/o/{name}", bucket, name) // variables are encoded strictly, so / becomes %2F
                .headers { it.setBearerAuth(token()) }
                .retrieve().body<Map<String, Any?>>()
            if ((existing?.get("metadata") as? Map<*, *>)?.get("fingerprint") != fingerprint) throw FeedbackConflictException()
        }
    }

    private fun client(timeout: Duration) = RestClient.builder()
        .requestFactory(JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()).apply {
            setReadTimeout(timeout)
        })
        .build()
}

private val credentials by lazy {
    GoogleCredentials.getApplicationDefault().createScoped("https://www.googleapis.com/auth/devstorage.read_write")
}

private fun storageToken(): String = synchronized(credentials) {
    credentials.refreshIfExpired()
    credentials.accessToken?.tokenValue ?: error("Cloud Storage access token is unavailable")
}

@Configuration
class FeedbackConfiguration {
    /** Feedback is off, and no Google credentials are needed, without `FEEDBACK_BUCKET`. */
    @Bean
    fun feedbackStore(settings: Settings): FeedbackStore? =
        settings.feedbackBucket.takeIf { it.isNotEmpty() }?.let { GcsFeedbackStore(it) }
}
