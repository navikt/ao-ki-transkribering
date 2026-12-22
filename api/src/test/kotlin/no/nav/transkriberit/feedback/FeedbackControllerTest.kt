package no.nav.transkriberit.feedback

import no.nav.transkriberit.llm.SummaryEvent
import no.nav.transkriberit.llm.SummaryJobs
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.put
import tools.jackson.databind.json.JsonMapper
import java.security.MessageDigest
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FakeFeedbackStore : FeedbackStore {
    val saved = linkedMapOf<String, Pair<String, String>>()
    var failure: Exception? = null

    override fun save(caseId: String, payload: String, fingerprint: String) {
        failure?.let { throw it }
        val existing = saved[caseId]
        if (existing != null && existing.second != fingerprint) throw FeedbackConflictException()
        saved.putIfAbsent(caseId, payload to fingerprint)
    }
}

private fun sha256(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

@SpringBootTest(properties = ["AUTH_REQUIRED=false", "NAIS_APP_IMAGE=image:1"])
@AutoConfigureMockMvc
class FeedbackControllerTest(
    @Autowired private val mvc: MockMvc,
    @Autowired private val store: FakeFeedbackStore,
    @Autowired private val jobs: SummaryJobs,
) {
    private val json = JsonMapper.builder().build()

    @TestConfiguration
    class Fakes {
        @Bean
        @Primary
        fun fakeFeedbackStore() = FakeFeedbackStore()
    }

    @BeforeEach
    fun reset() {
        store.saved.clear()
        store.failure = null
    }

    private fun submit(id: String, body: String, origin: String? = null) = mvc.put("/api/feedback/$id") {
        contentType = MediaType.APPLICATION_JSON
        content = body
        origin?.let { header("Origin", it) }
    }

    @Test
    fun `a package holds the rating, the comment and job metadata, never the transcript`() {
        val job = UUID.randomUUID().toString()
        jobs.submit(job, "local", "fingerprint", mapOf("modell" to "borealis-4b", "handling" to "referat",
            "scenario" to null, "prompt" to mapOf("id" to "referat")), { emit -> emit(SummaryEvent.Done("Hemmelig referat")) }, { "feil" })
        repeat(100) { if (jobs.status(job, "local")["status"] != "ferdig") Thread.sleep(20) }

        val submission = UUID.randomUUID().toString()
        val case = sha256("local:$submission")
        submit(submission.uppercase(), """{"rating": 4, "category": "summary_accuracy", "comment": "Bra", "job_id": "$job"}""")
            .andExpect {
                status { isOk() }
                header { string("Cache-Control", "no-store") }
                content { json("""{"case_id": "$case"}""", strict = true) }
            }
        val (payload, fingerprint) = store.saved.getValue(case)
        val saved = json.readTree(payload)
        assertEquals(listOf("schema_version", "case_id", "submitted_at", "feedback", "metadata", "trace_id"), saved.propertyNames().toList())
        assertEquals("""{"rating":4,"category":"summary_accuracy","comment":"Bra"}""", saved["feedback"].toString())
        assertEquals(listOf("release", "modell", "handling", "scenario", "prompt", "elapsed_s"), saved["metadata"].propertyNames().toList())
        assertEquals("image:1", saved["metadata"]["release"].asString())
        assertEquals(true, saved["trace_id"].isNull)
        assert("Hemmelig" !in payload)
        assertEquals(sha256("""{"category": "summary_accuracy", "comment": "Bra", "job_id": "$job", "rating": 4}"""), fingerprint)

        // A retry with the same content succeeds; different content for the same submission conflicts.
        submit(submission, """{"rating": 4, "category": "summary_accuracy", "comment": "Bra", "job_id": "$job"}""")
            .andExpect { status { isOk() } }
        submit(submission, """{"rating": 2, "category": "general"}""").andExpect {
            status { isConflict() }
            content { json("""{"detail": "Referansen er allerede brukt. Start en ny tilbakemelding."}""", strict = true) }
        }
    }

    @Test
    fun `invalid feedback is 422 without echoing input`() {
        for (body in listOf(
            """{"rating": true, "category": "general"}""", """{"rating": 5.0, "category": "general"}""",
            """{"rating": "5", "category": "general"}""", """{"rating": 6, "category": "general"}""",
            """{"rating": 3, "category": "other"}""", """{"rating": 3, "category": "general", "extra": 1}""",
            """{"rating": 3, "category": "general", "comment": "${"x".repeat(4001)}"}""",
            """{"rating": 3, "category": "general", "job_id": "nope"}""", "[]", "not json",
        )) {
            submit(UUID.randomUUID().toString(), body).andExpect {
                status { isUnprocessableContent() }
                content { json("""{"detail": "Kontroller vurderingen og tekstfeltene."}""", strict = true) }
            }
        }
        submit("not-a-uuid", """{"rating": 3, "category": "general"}""").andExpect { status { isUnprocessableContent() } }
        assertEquals(0, store.saved.size)
    }

    @Test
    fun `limits, origins, unknown jobs and storage errors`() {
        val valid = """{"rating": 3, "category": "general", "comment": "${"æ".repeat(4000)}"}"""
        submit(UUID.randomUUID().toString(), valid).andExpect { status { isOk() } }
        submit(UUID.randomUUID().toString(), " ".repeat(2 * 1024 * 1024) + valid).andExpect {
            status { isPayloadTooLarge() }
        }
        submit(UUID.randomUUID().toString(), valid, origin = "https://evil.invalid").andExpect {
            status { isForbidden() }
            content { json("""{"detail": "Ugyldig avsender"}""", strict = true) }
        }
        submit(UUID.randomUUID().toString(), valid, origin = "http://localhost").andExpect { status { isOk() } }
        submit(UUID.randomUUID().toString(), """{"rating": 3, "category": "general", "job_id": "${UUID.randomUUID()}"}""")
            .andExpect { status { isNotFound() } }
        store.failure = IllegalStateException("bucket=secret")
        submit(UUID.randomUUID().toString(), valid).andExpect {
            status { isServiceUnavailable() }
            content { json("""{"detail": "Kunne ikke lagre. Prøv igjen med samme tilbakemelding."}""", strict = true) }
        }
    }

    @Test
    fun `config reports that feedback is on`() {
        mvc.get("/api/feedback/config").andExpect {
            status { isOk() }
            header { string("Cache-Control", "no-store") }
            content { json("""{"enabled": true}""", strict = true) }
        }
    }
}

@SpringBootTest(properties = ["AUTH_REQUIRED=false"])
@AutoConfigureMockMvc
class FeedbackDisabledTest(@Autowired private val mvc: MockMvc, @Autowired(required = false) private val store: FeedbackStore?) {

    @Test
    fun `feedback is off without a bucket`() {
        assertNull(store)
        mvc.get("/api/feedback/config").andExpect { content { json("""{"enabled": false}""", strict = true) } }
        mvc.put("/api/feedback/${UUID.randomUUID()}") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"rating": 3, "category": "general"}"""
        }.andExpect {
            status { isServiceUnavailable() }
            content { json("""{"detail": "Tilbakemelding er ikke tilgjengelig nå."}""", strict = true) }
        }
    }
}
