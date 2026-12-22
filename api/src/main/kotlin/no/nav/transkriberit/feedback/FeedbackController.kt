package no.nav.transkriberit.feedback

import jakarta.servlet.http.HttpServletRequest
import no.nav.transkriberit.auth.claims
import no.nav.transkriberit.auth.ownerId
import no.nav.transkriberit.config.Settings
import no.nav.transkriberit.llm.Py
import no.nav.transkriberit.llm.PyJson
import no.nav.transkriberit.llm.SummaryJobs
import no.nav.transkriberit.llm.SummaryJson
import no.nav.transkriberit.llm.canonicalUuid
import no.nav.transkriberit.observability.LlmObservability
import no.nav.transkriberit.web.ApiException
import no.nav.transkriberit.web.originAllowed
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.core.JacksonException
import tools.jackson.databind.json.JsonMapper
import java.math.BigInteger
import java.security.MessageDigest
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

private const val MAX_BYTES = 2 * 1024 * 1024
private val CATEGORIES = setOf("general", "transcription", "speakers", "summary_accuracy", "missing_content", "speed", "usability")
private val JOB_METADATA = listOf("modell", "handling", "scenario", "prompt", "elapsed_s")
private val SUBMITTED_AT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSSxxx")

private fun sha256(text: String) =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

/** Validated feedback (`Feedback` in frontend/feedback.py): a rating, a category and a comment. */
data class Feedback(val rating: Int, val category: String, val comment: String, val jobId: String?) {
    fun toMap(): Map<String, Any?> =
        linkedMapOf("rating" to rating, "category" to category, "comment" to comment, "job_id" to jobId)

    companion object {
        fun parse(body: ByteArray): Feedback {
            fun invalid(): Nothing = throw ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "Kontroller vurderingen og tekstfeltene.")
            val data = try {
                SummaryJson.parse(String(body, Charsets.UTF_8)) as? Map<*, *>
            } catch (_: JacksonException) {
                null
            } ?: invalid()
            if (data.keys.any { it !in setOf("rating", "category", "comment", "job_id") }) invalid()
            // Strict int: JSON booleans, floats and strings are rejected.
            val rating = when (val value = data["rating"]) {
                is Int -> value
                is Long, is BigInteger -> 0
                else -> invalid()
            }.takeIf { it in 1..5 } ?: invalid()
            val category = (data["category"] as? String)?.takeIf { it in CATEGORIES } ?: invalid()
            val comment = if (data.containsKey("comment")) data["comment"] as? String ?: invalid() else ""
            if (Py.len(comment) > 4000) invalid()
            val jobId = data["job_id"]?.let { canonicalUuid(it as? String ?: invalid()) ?: invalid() }
            return Feedback(rating, category, comment, jobId)
        }
    }
}

/** Explicit user feedback stored in Cloud Storage. Transcripts, summaries and audio are never stored. */
@RestController
class FeedbackController(
    private val settings: Settings,
    private val jobs: SummaryJobs,
    private val store: FeedbackStore?,
    private val json: JsonMapper,
    private val observability: LlmObservability,
) {
    private val enabled get() = store != null

    @GetMapping("/api/feedback/config")
    fun config(): ResponseEntity<Map<String, Boolean>> =
        ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(mapOf("enabled" to enabled))

    @PutMapping("/api/feedback/{submission_id}")
    fun submit(@PathVariable("submission_id") submissionId: String, request: HttpServletRequest): ResponseEntity<Map<String, String>> {
        val submission = canonicalUuid(submissionId)
            ?: throw ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "Invalid request")
        val owner = ownerId(request.claims, settings.authRequired)
            ?: throw ApiException(HttpStatus.UNAUTHORIZED, "Innlogging kreves")
        if (store == null) throw ApiException(HttpStatus.SERVICE_UNAVAILABLE, "Tilbakemelding er ikke tilgjengelig nå.")
        if (!originAllowed(request, settings)) throw ApiException(HttpStatus.FORBIDDEN, "Ugyldig avsender")
        val raw = request.inputStream.readNBytes(MAX_BYTES + 1)
        if (raw.size > MAX_BYTES) throw ApiException(HttpStatus.CONTENT_TOO_LARGE, "Tilbakemeldingen er for stor.")
        val feedback = Feedback.parse(raw)
        val job = feedback.jobId?.let { jobs.read(it, owner) }
        val caseId = sha256("$owner:$submission")
        val fingerprint = sha256(PyJson.dumps(feedback.toMap(), compact = false, sortKeys = true))
        val metadata = linkedMapOf<String, Any?>("release" to settings.release)
        job?.let { data -> JOB_METADATA.filter(data::containsKey).forEach { metadata[it] = data[it] } }
        val payload = linkedMapOf(
            "schema_version" to 1,
            "case_id" to caseId,
            "submitted_at" to OffsetDateTime.now(ZoneOffset.UTC).format(SUBMITTED_AT),
            "feedback" to linkedMapOf("rating" to feedback.rating, "category" to feedback.category, "comment" to feedback.comment),
            "metadata" to metadata,
            "trace_id" to job?.get("trace_id"),
        )
        try {
            store.save(caseId, json.writeValueAsString(payload), fingerprint)
        } catch (_: FeedbackConflictException) {
            throw ApiException(HttpStatus.CONFLICT, "Referansen er allerede brukt. Start en ny tilbakemelding.")
        } catch (_: Exception) {
            // Storage errors may contain request data; do not log or return them.
            throw ApiException(HttpStatus.SERVICE_UNAVAILABLE, "Kunne ikke lagre. Prøv igjen med samme tilbakemelding.")
        }
        (job?.get("trace_id") as? String)?.let { observability.feedbackScore(caseId, it, feedback.rating) }
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(mapOf("case_id" to caseId))
    }
}
