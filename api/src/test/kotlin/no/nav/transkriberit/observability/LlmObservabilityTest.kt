package no.nav.transkriberit.observability

import com.sun.net.httpserver.HttpServer
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.exporter.internal.otlp.traces.TraceRequestMarshaler
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import io.opentelemetry.sdk.trace.data.SpanData
import no.nav.transkriberit.config.Settings
import no.nav.transkriberit.llm.CallOptions
import no.nav.transkriberit.llm.LlmClient
import no.nav.transkriberit.llm.SummaryEvent
import no.nav.transkriberit.llm.SummaryJobs
import no.nav.transkriberit.metrics.Metrics
import no.nav.transkriberit.modelapi.ModelApiAuth
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LlmObservabilityTest {
    private val exporter = InMemorySpanExporter.create()
    private var server: HttpServer? = null
    private val environment = mutableMapOf(
        "LANGFUSE_ENABLED" to "true", "LANGFUSE_BASE_URL" to "http://localhost:3000",
        "LANGFUSE_PUBLIC_KEY" to "pk-test-" + UUID.randomUUID(), "LANGFUSE_SECRET_KEY" to "PRIVATE_API_KEY",
        "LANGFUSE_ENVIRONMENT" to "local",
    )
    private val observability by lazy { LlmObservability.start(environment::get, exporter) }

    @AfterEach
    fun close() {
        observability.destroy()
        server?.stop(0)
    }

    private fun spans(): List<SpanData> = exporter.finishedSpanItems
    private fun SpanData.attribute(name: String): Any? = attributes.asMap().entries.firstOrNull { it.key.key == name }?.value
    private fun serialized(spans: List<SpanData>) = ByteArrayOutputStream().also {
        TraceRequestMarshaler.create(spans).writeBinaryTo(it)
    }.toString(Charsets.ISO_8859_1)

    @Test
    fun `disabled never starts the SDK`() {
        val disabled = LlmObservability.start(emptyMap<String, String>()::get, exporter)
        assertFalse(disabled.enabled)
        disabled.track("summary") { assertNull(it.traceId) }
        assertTrue(spans().isEmpty())
        assertFalse(disabled.feedbackScore("a".repeat(64), "b".repeat(32), 5))
    }

    @ParameterizedTest
    @ValueSource(strings = ["http://external.example", "https://user:secret@host.example", "https://host.example?secret=x", "ftp://localhost"])
    fun `insecure or credential-bearing endpoints disable export`(endpoint: String) {
        environment["LANGFUSE_BASE_URL"] = endpoint
        assertFalse(observability.enabled)
    }

    @Test
    fun `missing keys, unknown environments and non-SHA releases disable export`() {
        for ((key, value) in listOf("LANGFUSE_SECRET_KEY" to "", "LANGFUSE_ENVIRONMENT" to "staging", "LANGFUSE_RELEASE" to "v1.2")) {
            val env = environment + (key to value)
            assertFalse(LlmObservability.start(env::get, exporter).enabled, key)
        }
        assertTrue(LlmObservability.start((environment + ("LANGFUSE_BASE_URL" to "http://[::1]:3000/"))::get, exporter).enabled)
    }

    @ParameterizedTest
    @ValueSource(strings = ["borealis-4b", "borealis-12b", "borealis-4b:latest", "borealis-12b:latest"])
    fun `model names are canonical and allowlisted`(model: String) {
        observability.track("llm_call", model = model) {}
        assertEquals(model.removeSuffix(":latest"), spans().single().attribute("langfuse.observation.model.name"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["basis_0_4", "utfyllende_0_4", "generell_0_4", "egendefinert"])
    fun `versioned prompts are safe metadata`(template: String) {
        observability.track("summary", template = template) {}
        assertEquals(template, spans().single().attribute("langfuse.observation.metadata.template"))
    }

    @Test
    fun `lookalikes are not exported`() {
        observability.track("summary", template = "basis_0_4_PRIVATE") {
            observability.track("llm_call", model = "borealis-4b:PRIVATE") {}
        }
        assertEquals(listOf("other", "other"), spans().map {
            it.attribute("langfuse.observation.metadata.template") ?: it.attribute("langfuse.observation.model.name")
        })
        assertFalse("PRIVATE" in serialized(spans()))
    }

    @Test
    fun `spans match what the Python SDK exports`() {
        environment["LANGFUSE_RELEASE"] = "abcdef1"
        observability.track("summary", template = "basis_0_4") {
            observability.track("llm_call", model = "borealis-4b") { observability.recordUsage(mapOf("prompt_tokens" to 3, "completion_tokens" to 2)) }
        }
        val (call, summary) = spans()
        assertEquals(mapOf(
            "langfuse.environment" to "local", "langfuse.observation.level" to "DEFAULT",
            "langfuse.observation.metadata.outcome" to "ok", "langfuse.observation.metadata.schema_version" to 1L,
            "langfuse.observation.model.name" to "borealis-4b", "langfuse.observation.type" to "generation",
            "langfuse.observation.usage_details" to """{"input": 3, "output": 2}""", "langfuse.release" to "abcdef1",
        ), call.attributes.asMap().mapKeys { it.key.key })
        assertEquals(mapOf(
            "langfuse.environment" to "local", "langfuse.observation.level" to "DEFAULT",
            "langfuse.observation.metadata.outcome" to "ok", "langfuse.observation.metadata.schema_version" to 1L,
            "langfuse.observation.metadata.template" to "basis_0_4", "langfuse.observation.type" to "span",
            "langfuse.release" to "abcdef1",
        ), summary.attributes.asMap().mapKeys { it.key.key })
        assertEquals(summary.spanId, call.parentSpanId)
        assertEquals(summary.traceId, call.traceId)
        assertFalse(summary.parentSpanContext.isValid)
        assertEquals("langfuse-sdk", call.instrumentationScopeInfo.name)
        assertEquals(StatusCode.UNSET, call.status.statusCode)
        for (span in spans()) assertEquals(setOf("service.name"), span.resource.attributes.asMap().keys.map { it.key }.toSet())
    }

    @Test
    fun `usage keeps only provider-reported integer counts`() {
        observability.recordUsage(mapOf("prompt_tokens" to 1))
        observability.track("llm_call", model = "borealis-4b") {
            observability.recordUsage(mapOf("prompt_tokens" to true, "completion_tokens" to 5L, "secret" to "PRIVATE"))
        }
        observability.track("llm_call", model = "borealis-4b") { observability.recordUsage(mapOf("prompt_tokens" to -1, "completion_tokens" to "7")) }
        assertEquals(listOf("""{"output": 5}""", null), spans().map { it.attribute("langfuse.observation.usage_details") })
    }

    @Test
    fun `failures export a bounded outcome without exception text`() {
        assertFailsWith<IllegalStateException> {
            observability.track("summary", template = "PRIVATE") {
                observability.track("llm_call", model = "PRIVATE") { error("PRIVATE_EXCEPTION") }
            }
        }
        assertFailsWith<InterruptedException> { observability.track("llm_call", model = "borealis-4b") { throw InterruptedException() } }
        assertEquals(listOf("error", "error", "cancelled"), spans().map { it.attribute("langfuse.observation.metadata.outcome") })
        for (span in spans()) {
            assertEquals("ERROR", span.attribute("langfuse.observation.level"))
            assertEquals(StatusCode.ERROR, span.status.statusCode)
            assertEquals("", span.status.description)
            assertTrue(span.events.isEmpty())
        }
        assertFalse("PRIVATE" in serialized(spans()))
    }

    @Test
    fun `a broken exporter cannot change the result`() {
        val broken = LlmObservability.start(environment::get, object : io.opentelemetry.sdk.trace.export.SpanExporter {
            override fun export(spans: Collection<SpanData>) = throw IllegalStateException("PRIVATE")
            override fun flush() = io.opentelemetry.sdk.common.CompletableResultCode.ofSuccess()
            override fun shutdown() = io.opentelemetry.sdk.common.CompletableResultCode.ofSuccess()
        })
        assertEquals("unchanged", broken.track("llm_call", model = "borealis-4b") { "unchanged" })
    }

    @Test
    fun `a summary job exports nested calls without job data and records the trace`() {
        val jobs = SummaryJobs(Settings.from(emptyMap<String, String>()::get), Metrics(SimpleMeterRegistry()), observability)
        val key = UUID.randomUUID().toString()
        jobs.submit(key, "PRIVATE_OWNER", "PRIVATE_FINGERPRINT", mapOf("scenario" to "basis_0_4", "transkripsjon" to "PRIVATE"), { emit ->
            observability.track("llm_call", model = "borealis-4b") { observability.recordUsage(mapOf("prompt_tokens" to 10, "completion_tokens" to 5)) }
            emit(SummaryEvent.Done("PRIVATE_RESULT", null))
        }) { "PRIVATE_ERROR" }
        repeat(100) { if (jobs.status(key, "PRIVATE_OWNER")["status"] != "ferdig") Thread.sleep(20) }
        assertEquals("ferdig", jobs.status(key, "PRIVATE_OWNER")["status"])
        val (call, summary) = spans()
        assertEquals(summary.spanId, call.parentSpanId)
        assertEquals(summary.traceId, jobs.read(key, "PRIVATE_OWNER")["trace_id"])
        assertFalse("trace_id" in jobs.status(key, "PRIVATE_OWNER"))
        val payload = serialized(spans())
        assertFalse("PRIVATE" in payload || key in payload)
        jobs.destroy()
    }

    @Test
    fun `the model client records provider usage on its call`() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/v1/chat/completions") { exchange ->
                val body = """{"choices":[{"message":{"content":"PRIVATE_RESPONSE"}}],"usage":{"prompt_tokens":101,"completion_tokens":17,"secret":"x"}}"""
                exchange.sendResponseHeaders(200, body.length.toLong())
                exchange.responseBody.use { it.write(body.toByteArray()) }
            }
            start()
        }
        val settings = Settings.from(mapOf("AI_PROXY_URL" to "http://127.0.0.1:${server!!.address.port}")::get)
        val client = LlmClient(settings, ModelApiAuth(settings), Metrics(SimpleMeterRegistry()), observability)
        val text = observability.track("summary", template = "generell_0_4") {
            client.call("PRIVATE_SYSTEM", "PRIVATE_TRANSCRIPT", "borealis-12b", CallOptions(raw = true))
        }
        assertEquals("PRIVATE_RESPONSE", text)
        val (call, summary) = spans()
        assertEquals(summary.spanId, call.parentSpanId)
        assertEquals("""{"input": 101, "output": 17}""", call.attribute("langfuse.observation.usage_details"))
        assertEquals("borealis-12b", call.attribute("langfuse.observation.model.name"))
        assertFalse("PRIVATE" in serialized(spans()))
    }

    @Test
    fun `feedback scores send only the numeric rating`() {
        val requests = mutableListOf<Pair<String?, String>>()
        var status = 200
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/api/public/scores") { exchange ->
                requests += exchange.requestHeaders.getFirst("Authorization") to exchange.requestBody.readAllBytes().decodeToString()
                exchange.sendResponseHeaders(status, -1)
                exchange.close()
            }
            start()
        }
        environment["LANGFUSE_BASE_URL"] = "http://127.0.0.1:${server!!.address.port}"
        val case = "c".repeat(64)
        val trace = "d".repeat(32)
        assertTrue(observability.feedbackScore(case, trace, 4))
        status = 500
        assertFalse(observability.feedbackScore(case, trace, 4))
        assertFalse(observability.feedbackScore("not-a-case", trace, 4))
        assertEquals(2, requests.size)
        val (auth, body) = requests.first()
        assertEquals(LangfuseConfig.from(environment::get).basicAuth, auth)
        assertEquals("""{"id": "$case", "traceId": "$trace", "name": "session_usefulness", "value": 4, "dataType": "NUMERIC"}""", body)
    }

    @Test
    fun `the OTLP exporter posts to the Langfuse endpoint with project auth`() {
        val requests = mutableListOf<Triple<String, String?, ByteArray>>()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                synchronized(requests) {
                    requests += Triple(exchange.requestURI.path, exchange.requestHeaders.getFirst("Authorization"), exchange.requestBody.readAllBytes())
                }
                exchange.sendResponseHeaders(200, -1)
                exchange.close()
            }
            start()
        }
        environment["LANGFUSE_BASE_URL"] = "http://localhost:${server!!.address.port}/"
        val real = LlmObservability.start(environment::get)
        real.track("summary", template = "PRIVATE") { real.track("llm_call", model = "borealis-4b") {} }
        real.flush()
        real.destroy()
        val (path, auth, body) = synchronized(requests) { requests.single() }
        assertEquals("/api/public/otel/v1/traces", path)
        assertEquals(LangfuseConfig.from(environment::get).basicAuth, auth)
        val text = body.toString(Charsets.ISO_8859_1)
        assertTrue("langfuse.observation.type" in text && "transkriberit-llm" in text)
        assertFalse("PRIVATE" in text)
    }

    @Test
    fun `unknown observation names are rejected`() {
        assertFailsWith<IllegalArgumentException> { observability.track("PRIVATE") {} }
    }
}
