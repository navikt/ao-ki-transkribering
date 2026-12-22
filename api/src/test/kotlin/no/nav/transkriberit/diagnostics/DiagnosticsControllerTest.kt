package no.nav.transkriberit.diagnostics

import io.micrometer.core.instrument.MeterRegistry
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import kotlin.test.assertEquals

private const val RECORDING = "6f1c8f9e-2b3a-4c5d-8e7f-001122334455"

@SpringBootTest(properties = ["AUTH_REQUIRED=false"])
@AutoConfigureMockMvc
class DiagnosticsControllerTest(@Autowired private val mvc: MockMvc, @Autowired private val registry: MeterRegistry) {

    private fun post(path: String, body: String) = mvc.post(path) {
        contentType = MediaType.APPLICATION_JSON
        content = body
    }

    private val close = """"recording_id": "$RECORDING", "code": 1006, "elapsed_s": 12, "buffered_bytes": 0,
        "online": true, "visibility": "visible", "audio_state": "running""""

    private val capture = """"recording_id": "$RECORDING", "kind": "capture_stopped", "elapsed_s": 42.5,
        "duration_s": 1, "visibility": "hidden", "audio_state": "running", "wake_lock": "held", "track_state": "live""""

    @Test
    fun `valid reports are accepted without a body`() {
        post("/api/diagnostics/usage", """{"meeting_id": "$RECORDING", "action": "copy_summary"}""")
            .andExpect { status { isNoContent() }; content { string("") } }
        post("/api/diagnostics/recording-close", "{$close}").andExpect { status { isNoContent() } }
        post("/api/diagnostics/recording-close", """{$close, "was_clean": null, "last_message_age_s": 1.5, "heartbeat_count": 3}""")
            .andExpect { status { isNoContent() } }
        post("/api/diagnostics/recording-capture", """{$capture, "reason": null}""").andExpect { status { isNoContent() } }
    }

    @Test
    fun `invalid reports are 422 like Pydantic`() {
        for ((path, body) in listOf(
            "/api/diagnostics/usage" to """{"meeting_id": "$RECORDING", "action": "delete_everything"}""",
            "/api/diagnostics/usage" to """{"meeting_id": "not-a-uuid", "action": "copy_summary"}""",
            "/api/diagnostics/usage" to """{"meeting_id": "$RECORDING", "action": "copy_summary", "text": "secret"}""",
            "/api/diagnostics/usage" to "not json",
            "/api/diagnostics/recording-close" to """{${close.replace("1006", "999")}}""",
            "/api/diagnostics/recording-close" to """{${close.replace("12,", "1e9,")}}""",
            "/api/diagnostics/recording-close" to """{${close.replace("\"online\": true", "\"online\": \"yes\"")}}""",
            "/api/diagnostics/recording-close" to """{$close, "heartbeat_count": null}""",
            "/api/diagnostics/recording-close" to """{$close, "heartbeat_count": 1.5}""",
            // `reason` may be null, but Pydantic still requires the key.
            "/api/diagnostics/recording-capture" to "{$capture}",
        )) {
            post(path, body).andExpect { status { isUnprocessableContent() } }
        }
    }

    @Test
    fun `usage and stopped captures are counted`() {
        fun actions() = registry.find("transkriberit.ui.actions").tag("action", "new_meeting").counter()?.count() ?: 0.0
        fun stops() = registry.find("transkriberit.recording.elapsed").summary()?.count() ?: 0L
        val before = actions() to stops()
        post("/api/diagnostics/usage", """{"meeting_id": "$RECORDING", "action": "new_meeting"}""")
        post("/api/diagnostics/recording-capture", """{$capture, "reason": "track_ended"}""")
        post("/api/diagnostics/recording-capture", """{${capture.replace("capture_stopped", "track_changed")}, "reason": null}""")
        assertEquals(before.first + 1 to before.second + 1, actions() to stops())
    }
}
