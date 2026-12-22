package no.nav.transkriberit.llm

import jakarta.servlet.http.HttpServletRequest
import no.nav.transkriberit.auth.claims
import no.nav.transkriberit.auth.ownerId
import no.nav.transkriberit.config.Settings
import no.nav.transkriberit.diagnostics.Diagnostics
import no.nav.transkriberit.web.ApiException
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController

private val HEX = Regex("[0-9a-fA-F]{32}")

/** Python's `UUID(value)`: accepts braces, `urn:uuid:` and missing hyphens; null when invalid. */
fun canonicalUuid(value: String): String? {
    var hex = value.replace("urn:", "").replace("uuid:", "").trim('{', '}').replace("-", "")
    if (!HEX.matches(hex)) return null
    hex = hex.lowercase()
    return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20)}"
}

/** Summary jobs the web app starts and polls (frontend/routes/referat.py). */
@RestController
class LlmJobController(
    private val settings: Settings,
    private val logic: SummaryLogic,
    private val jobs: SummaryJobs,
    private val client: LlmClient,
) {
    private val limits = LlmLimits.from(settings)

    private fun invalid(): Nothing = throw ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "Invalid request")

    private fun owner(request: HttpServletRequest) =
        ownerId(request.claims, settings.authRequired) ?: throw ApiException(HttpStatus.UNAUTHORIZED, "Innlogging kreves")

    @PostMapping("/api/llm/handlinger/{handling_id}/jobber/{jobb_id}")
    fun start(
        @PathVariable("handling_id") actionId: String,
        @PathVariable("jobb_id") jobId: String,
        @RequestBody(required = false) body: String?,
        @RequestHeader("X-Meeting-ID", required = false) meetingHeader: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Map<String, Any?>> {
        val key = canonicalUuid(jobId) ?: invalid()
        val meeting = meetingHeader?.let { canonicalUuid(it) ?: invalid() }
        val summary = logic.parse(body ?: invalid())
        if (Py.strip(summary.transkripsjon).isEmpty()) throw ApiException(HttpStatus.BAD_REQUEST, "Transkripsjon mangler")
        val action = logic.action(actionId)
        val scenario = logic.prompt(action, summary).third
        val fingerprint = logic.fingerprint(action, summary)
        val model = summary.modell ?: settings.llmModel
        val normalise = logic.normalisesOutput(action, summary)

        val generate: (Emit) -> Unit = { emit ->
            Diagnostics.event("llm.summary_context", "job_id" to key, "model" to model, "scenario" to scenario)
            logic.events(action, summary, client, client, limits) { event ->
                emit(if (event is SummaryEvent.Done && normalise) event.copy(tekst = Normalization.toBokmal(event.tekst)) else event)
            }
        }
        val status = Diagnostics.withMeeting(meeting) {
            jobs.submit(key, owner(request), fingerprint,
                linkedMapOf<String, Any?>("modell" to model, "handling" to action.id, "scenario" to scenario) +
                    logic.metadata(action, summary),
                generate, SummaryLogic::jobError)
        }
        return ResponseEntity.status(HttpStatus.ACCEPTED).header("Cache-Control", "no-store").body(status)
    }

    @GetMapping("/api/llm/jobber/{jobb_id}")
    fun status(@PathVariable("jobb_id") jobId: String, request: HttpServletRequest): ResponseEntity<Map<String, Any?>> {
        val key = canonicalUuid(jobId) ?: invalid()
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(jobs.status(key, owner(request)))
    }
}
