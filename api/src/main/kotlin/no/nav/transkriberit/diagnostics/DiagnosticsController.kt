package no.nav.transkriberit.diagnostics

import no.nav.transkriberit.llm.SummaryJson
import no.nav.transkriberit.llm.canonicalUuid
import no.nav.transkriberit.metrics.Metrics
import no.nav.transkriberit.web.ApiException
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import tools.jackson.core.JacksonException
import java.math.BigDecimal
import java.math.BigInteger

private const val WEEK = 604800.0
private val AUDIO_STATES = setOf("running", "suspended", "closed", "interrupted", "unknown")

/**
 * A validated report body, like a Pydantic model with `extra="forbid"`. Fields are read in model order so
 * the logged event has the same shape as Python's `model_dump(mode="json")`.
 */
private class Report(body: String?, private val allowed: Set<String>) {
    private val data: Map<*, *> = try {
        SummaryJson.parse(body ?: invalid()) as? Map<*, *>
    } catch (_: JacksonException) {
        null
    } ?: invalid()
    val fields = linkedMapOf<String, Any?>()

    init {
        if (data.keys.any { it !in allowed }) invalid()
    }

    private fun value(name: String, required: Boolean): Any? {
        if (required && !data.containsKey(name)) invalid()
        return data[name]
    }

    fun uuid(name: String, required: Boolean = true) {
        val raw = value(name, required)
        fields[name] = if (raw == null && !required) null else canonicalUuid(raw as? String ?: invalid()) ?: invalid()
    }

    /** [nullable] alone means the key is required but may be null, as Pydantic treats `X | None` without a default. */
    fun choice(name: String, options: Set<String>, required: Boolean = true, nullable: Boolean = !required) {
        val raw = value(name, required)
        fields[name] = if (raw == null && nullable) null else (raw as? String)?.takeIf { it in options } ?: invalid()
    }

    fun bool(name: String) {
        fields[name] = value(name, true) as? Boolean ?: invalid()
    }

    fun optionalBool(name: String) {
        val raw = value(name, false)
        fields[name] = if (raw == null) null else raw as? Boolean ?: invalid()
    }

    fun integer(name: String, range: LongRange, default: Long? = null) {
        val raw = value(name, default == null) ?: if (data.containsKey(name)) invalid() else default
        val number = when (raw) {
            is Int, is Long -> (raw as Number).toLong()
            is BigInteger -> raw.takeIf { it.bitLength() < 64 }?.toLong() ?: invalid()
            is Double -> raw.takeIf { it.isFinite() && it % 1.0 == 0.0 && Math.abs(it) < 9.0e18 }?.toLong() ?: invalid()
            is BigDecimal -> try { raw.longValueExact() } catch (_: ArithmeticException) { invalid() }
            else -> invalid()
        }
        fields[name] = number.takeIf { it in range } ?: invalid()
    }

    fun seconds(name: String, required: Boolean = true) {
        val raw = value(name, required)
        if (raw == null && !required) {
            fields[name] = null
            return
        }
        val number = when (raw) {
            is Int, is Long, is BigInteger, is Double, is BigDecimal -> (raw as Number).toDouble()
            else -> invalid()
        }
        fields[name] = number.takeIf { it.isFinite() && it in 0.0..WEEK } ?: invalid()
    }

    companion object {
        fun invalid(): Nothing = throw ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "Invalid request")
    }
}

/** Content-free browser diagnostics (frontend/routes/sanntid.py). Client reports are evidence, not proof. */
@RestController
class DiagnosticsController(private val metrics: Metrics) {

    @PostMapping("/api/diagnostics/usage")
    fun usage(@RequestBody(required = false) body: String?): ResponseEntity<Void> {
        val report = Report(body, setOf("meeting_id", "action")).apply {
            uuid("meeting_id")
            choice("action", USAGE_ACTIONS)
        }
        metrics.uiAction(report.fields["action"] as String)
        Diagnostics.event("usage.button_pressed", *report.fields.toList().toTypedArray())
        return ResponseEntity.noContent().build()
    }

    @PostMapping("/api/diagnostics/recording-close")
    fun recordingClose(@RequestBody(required = false) body: String?): ResponseEntity<Void> {
        val report = Report(body, CLOSE_FIELDS).apply {
            uuid("recording_id")
            integer("code", 1000L..4999L)
            seconds("elapsed_s")
            integer("buffered_bytes", 0L..(1L shl 53))
            bool("online")
            choice("visibility", setOf("visible", "hidden", "unknown"))
            choice("audio_state", AUDIO_STATES)
            optionalBool("was_clean")
            seconds("last_message_age_s", required = false)
            seconds("last_heartbeat_age_s", required = false)
            integer("heartbeat_count", 0L..1_000_000L, default = 0)
        }
        Diagnostics.event("recording.browser_closed", *report.fields.toList().toTypedArray())
        return ResponseEntity.noContent().build()
    }

    @PostMapping("/api/diagnostics/recording-capture")
    fun recordingCapture(@RequestBody(required = false) body: String?): ResponseEntity<Void> {
        val report = Report(body, CAPTURE_FIELDS).apply {
            uuid("meeting_id", required = false)
            uuid("recording_id")
            choice("kind", CAPTURE_KINDS)
            seconds("elapsed_s")
            seconds("duration_s")
            choice("visibility", setOf("visible", "hidden"))
            choice("audio_state", AUDIO_STATES)
            choice("wake_lock", setOf("held", "released", "unavailable", "unsupported"))
            choice("track_state", setOf("live", "muted", "ended"))
            choice("reason", setOf("track_ended", "track_muted", "audio_suspended", "clock_gap", "no_frames"), nullable = true)
        }
        if (report.fields["kind"] == "capture_stopped") metrics.recordingElapsed(report.fields["elapsed_s"] as Double)
        Diagnostics.event("recording.browser_capture", *report.fields.toList().toTypedArray())
        return ResponseEntity.noContent().build()
    }

    private companion object {
        val USAGE_ACTIONS = setOf(
            "start_recording", "stop_recording", "generate_summary", "copy_summary",
            "copy_transcript", "open_feedback", "new_meeting",
        )
        val CLOSE_FIELDS = setOf(
            "recording_id", "code", "elapsed_s", "buffered_bytes", "online", "visibility", "audio_state",
            "was_clean", "last_message_age_s", "last_heartbeat_age_s", "heartbeat_count",
        )
        val CAPTURE_FIELDS = setOf(
            "meeting_id", "recording_id", "kind", "elapsed_s", "duration_s", "visibility", "audio_state",
            "wake_lock", "track_state", "reason",
        )
        val CAPTURE_KINDS = setOf(
            "visibility_changed", "audio_state_changed", "track_changed", "wake_lock_changed",
            "capture_interrupted", "capture_recovered", "resume_failed", "capture_stopped",
        )
    }
}
