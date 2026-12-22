package no.nav.transkriberit.observability

import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.context.Context
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.resources.Resource
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.data.DelegatingSpanData
import io.opentelemetry.sdk.trace.data.EventData
import io.opentelemetry.sdk.trace.data.LinkData
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import io.opentelemetry.sdk.trace.export.SpanExporter
import io.opentelemetry.sdk.trace.samplers.Sampler
import no.nav.transkriberit.diagnostics.Diagnostics
import no.nav.transkriberit.metrics.outcome
import org.springframework.beans.factory.DisposableBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Base64
import java.util.concurrent.TimeUnit

/** Langfuse connection from LANGFUSE_*; [from] throws on anything unsafe, and the caller then disables tracing. */
class LangfuseConfig(val baseUrl: String, val publicKey: String, val secretKey: String, val environment: String, val release: String) {
    val basicAuth: String get() = "Basic " + Base64.getEncoder().encodeToString("$publicKey:$secretKey".toByteArray())

    companion object {
        private val LOCAL_HOSTS = setOf("localhost", "127.0.0.1", "::1")

        fun from(env: (String) -> String?): LangfuseConfig {
            val url = requireNotNull(env("LANGFUSE_BASE_URL")).trimEnd('/')
            val parsed = URI(url)
            val host = parsed.host?.removePrefix("[")?.removeSuffix("]")
            require(parsed.rawUserInfo == null && parsed.rawQuery == null && parsed.rawFragment == null && !host.isNullOrEmpty()) {
                "Invalid endpoint"
            }
            require(parsed.scheme == "https" || (parsed.scheme == "http" && host in LOCAL_HOSTS)) { "HTTPS required outside localhost" }
            val public = requireNotNull(env("LANGFUSE_PUBLIC_KEY"))
            val secret = requireNotNull(env("LANGFUSE_SECRET_KEY"))
            require(public.isNotEmpty() && secret.isNotEmpty()) { "Missing credentials" }
            val environment = env("LANGFUSE_ENVIRONMENT") ?: "local"
            require(environment in setOf("local", "dev", "prod")) { "Invalid environment" }
            val release = env("LANGFUSE_RELEASE").orEmpty()
            require(release.isEmpty() || Regex("[0-9a-f]{7,40}").matches(release)) { "Release must be a Git SHA" }
            return LangfuseConfig(url, public, secret, environment, release.ifEmpty { "unknown" })
        }
    }
}

/** One observation; set [outcome] before the block ends to report something other than "ok". */
class LlmObservation internal constructor(internal val span: Span?) {
    var outcome = "ok"

    /** 32 hex characters, or null when tracing is off. */
    val traceId: String? get() = span?.spanContext?.traceId
}

/**
 * Optional, content-free Langfuse observations on an isolated tracer provider (shared/services/llm_observability.py).
 * Spans carry only allowlisted attributes, named and formatted as the Python Langfuse SDK exports them, so traces
 * look the same in Langfuse whichever API produced them. No failure here may change a generation result.
 */
class LlmObservability private constructor(private val config: LangfuseConfig?, private val provider: SdkTracerProvider?) :
    DisposableBean {
    private val tracer: Tracer? = provider?.get(SCOPE)
    private val current = ThreadLocal<Span?>()
    private val http by lazy {
        HttpClient.newBuilder().connectTimeout(SCORE_TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build()
    }

    val enabled: Boolean get() = tracer != null

    fun <T> track(name: String, model: String? = null, template: String? = null, block: (LlmObservation) -> T): T {
        require(name in NAMES) { "Unknown LLM observation" }
        val parent = current.get()
        val span = tracer?.let { tracer -> safe { start(tracer, name, model, template, parent) } }
        val observation = LlmObservation(span)
        current.set(span)
        try {
            return block(observation)
        } catch (exception: Throwable) {
            observation.outcome = outcome(exception)
            throw exception
        } finally {
            if (parent == null) current.remove() else current.set(parent)
            if (span != null) safe {
                val ok = observation.outcome == "ok"
                span.setAttribute(OUTCOME, observation.outcome)
                span.setAttribute(LEVEL, if (ok) "DEFAULT" else "ERROR")
                if (!ok) span.setStatus(StatusCode.ERROR)
                span.end()
            }
        }
    }

    private fun start(tracer: Tracer, name: String, model: String?, template: String?, parent: Span?): Span {
        val config = checkNotNull(config)
        val builder = tracer.spanBuilder(name).setSpanKind(SpanKind.INTERNAL)
        if (parent != null) builder.setParent(Context.root().with(parent)) else builder.setNoParent()
        builder.setAttribute(TYPE, if (name == "summary") "span" else "generation")
        if (name != "summary") builder.setAttribute(MODEL, MODELS[model] ?: "other")
        builder.setAttribute(SCHEMA_VERSION, 1L)
        if (template != null) builder.setAttribute(TEMPLATE, if (template in TEMPLATES) template else "other")
        builder.setAttribute(ENVIRONMENT, config.environment)
        builder.setAttribute(RELEASE, config.release)
        return builder.startSpan()
    }

    /** Only provider-reported integer counts, never response payloads or estimates. */
    fun recordUsage(usage: Any?) {
        val span = current.get() ?: return
        if (usage !is Map<*, *>) return
        val counts = listOf("prompt_tokens" to "input", "completion_tokens" to "output").mapNotNull { (source, target) ->
            val value = usage[source]
            if ((value is Int || value is Long) && (value as Number).toLong() in 0..100_000_000) "\"$target\": $value" else null
        }
        if (counts.isNotEmpty()) safe { span.setAttribute(USAGE, counts.joinToString(", ", "{", "}")) }
    }

    /** Synchronous acknowledgement; only the numeric rating leaves the case store. */
    fun feedbackScore(caseId: String, traceId: String, rating: Int): Boolean {
        val config = config ?: return false
        return try {
            require(HEX64.matches(caseId) && HEX32.matches(traceId)) { "Unexpected identifier" }
            val body = """{"id": "$caseId", "traceId": "$traceId", "name": "session_usefulness", "value": $rating, "dataType": "NUMERIC"}"""
            val request = HttpRequest.newBuilder(URI(config.baseUrl + "/api/public/scores")).timeout(SCORE_TIMEOUT)
                .header("Authorization", config.basicAuth).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build()
            val status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
            check(status in 200..299) { "Score rejected" }
            true
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            Diagnostics.event("llm.feedback_score_unavailable")
            false
        } catch (_: Exception) {
            Diagnostics.event("llm.feedback_score_unavailable")
            false
        }
    }

    /** Exports finished spans now. */
    fun flush() {
        provider?.let { safe { it.forceFlush().join(5, TimeUnit.SECONDS) } }
    }

    override fun destroy() {
        val provider = provider ?: return
        try {
            provider.shutdown().join(5, TimeUnit.SECONDS)
        } catch (_: Exception) {
            Diagnostics.event("llm.observability_shutdown_failed")
        }
    }

    private inline fun <T> safe(action: () -> T): T? = try {
        action()
    } catch (_: Exception) {
        null
    }

    companion object {
        private const val SCOPE = "langfuse-sdk"
        internal val NAMES = setOf("summary", "llm_call", "llm_stream")
        private val MODELS = mapOf(
            "borealis-4b" to "borealis-4b", "borealis-4b:latest" to "borealis-4b",
            "borealis-12b" to "borealis-12b", "borealis-12b:latest" to "borealis-12b",
        )
        private val TEMPLATES = setOf("egendefinert", "basis_0_4", "utfyllende_0_4", "generell_0_4")
        private val TYPE = AttributeKey.stringKey("langfuse.observation.type")
        private val MODEL = AttributeKey.stringKey("langfuse.observation.model.name")
        private val USAGE = AttributeKey.stringKey("langfuse.observation.usage_details")
        private val LEVEL = AttributeKey.stringKey("langfuse.observation.level")
        private val ENVIRONMENT = AttributeKey.stringKey("langfuse.environment")
        private val RELEASE = AttributeKey.stringKey("langfuse.release")
        private val TEMPLATE = AttributeKey.stringKey("langfuse.observation.metadata.template")
        private val OUTCOME = AttributeKey.stringKey("langfuse.observation.metadata.outcome")
        private val SCHEMA_VERSION = AttributeKey.longKey("langfuse.observation.metadata.schema_version")
        internal val ATTRIBUTES: Set<AttributeKey<*>> =
            setOf(TYPE, MODEL, USAGE, LEVEL, ENVIRONMENT, RELEASE, TEMPLATE, OUTCOME, SCHEMA_VERSION)
        private val SCORE_TIMEOUT = Duration.ofSeconds(3)
        private val HEX32 = Regex("[0-9a-f]{32}")
        private val HEX64 = Regex("[0-9a-f]{64}")

        fun disabled() = LlmObservability(null, null)

        /**
         * Tracing is on only when LANGFUSE_ENABLED is "true" and the configuration is safe. [exporter] replaces
         * the OTLP exporter in tests, which then get each span as it ends.
         */
        fun start(env: (String) -> String?, exporter: SpanExporter? = null): LlmObservability {
            if (env("LANGFUSE_ENABLED")?.lowercase() != "true") return disabled()
            var provider: SdkTracerProvider? = null
            return try {
                val config = LangfuseConfig.from(env)
                val target = exporter ?: OtlpHttpSpanExporter.builder()
                    .setEndpoint(config.baseUrl + "/api/public/otel/v1/traces")
                    .addHeader("Authorization", config.basicAuth)
                    .setTimeout(Duration.ofSeconds(2))
                    .build()
                val filtered = AllowlistExporter(target)
                provider = SdkTracerProvider.builder()
                    .setResource(Resource.create(Attributes.of(AttributeKey.stringKey("service.name"), "transkriberit-llm")))
                    .setSampler(Sampler.alwaysOn())
                    .addSpanProcessor(
                        if (exporter != null) SimpleSpanProcessor.create(filtered)
                        else BatchSpanProcessor.builder(filtered).setMaxExportBatchSize(32).setScheduleDelay(Duration.ofSeconds(5)).build(),
                    )
                    .build()
                LlmObservability(config, provider).also { Diagnostics.event("llm.observability_enabled") }
            } catch (_: Exception) {
                provider?.let { runCatching { it.shutdown() } }
                // Configuration and exporter errors must never expose credentials or stop inference.
                Diagnostics.event("llm.observability_unavailable")
                disabled()
            }
        }
    }
}

/** Second line of defence: only our observation names and allowlisted attributes reach the exporter. */
private class AllowlistExporter(private val delegate: SpanExporter) : SpanExporter {
    override fun export(spans: Collection<SpanData>): CompletableResultCode {
        val allowed = spans.filter { it.name in LlmObservability.NAMES }.map { span ->
            val builder = Attributes.builder()
            span.attributes.forEach { key, value ->
                @Suppress("UNCHECKED_CAST")
                if (key in LlmObservability.ATTRIBUTES) builder.put(key as AttributeKey<Any>, value)
            }
            val attributes = builder.build()
            object : DelegatingSpanData(span) {
                override fun getAttributes(): Attributes = attributes
                override fun getTotalAttributeCount(): Int = attributes.size()
                override fun getEvents(): List<EventData> = emptyList()
                override fun getTotalRecordedEvents(): Int = 0
                override fun getLinks(): List<LinkData> = emptyList()
                override fun getTotalRecordedLinks(): Int = 0
            }
        }
        return if (allowed.isEmpty()) CompletableResultCode.ofSuccess() else delegate.export(allowed)
    }

    override fun flush(): CompletableResultCode = delegate.flush()

    override fun shutdown(): CompletableResultCode = delegate.shutdown()
}

@Configuration
class LlmObservabilityConfiguration {
    @Bean
    fun llmObservability(environment: Environment): LlmObservability = LlmObservability.start(environment::getProperty)
}
