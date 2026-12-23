package no.nav.transkriberit.metrics

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.DistributionSummary
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import org.springframework.stereotype.Component
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestClientResponseException
import java.net.SocketTimeoutException
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

val OPERATIONS = setOf(
    "summary_job", "recording_chunk", "transcription_upload", "speech_request",
    "llm_generate", "llm_stream", "model_listing", "token_count",
)
val OUTCOMES = setOf("ok", "error", "cancelled", "timeout", "auth", "busy", "unavailable")
private val BUCKETS = doubleArrayOf(.05, .1, .25, .5, 1.0, 2.0, 5.0, 10.0, 15.0, 30.0, 60.0, 120.0, 300.0, 600.0, 1200.0)

/** Maps a failure to the bounded outcome label used by the alerts. */
fun outcome(exception: Throwable): String {
    if (exception is InterruptedException) return "cancelled"
    val chain = generateSequence(exception) { it.cause }.toList()
    if (chain.any { it is TimeoutException || it is HttpTimeoutException || it is SocketTimeoutException }) return "timeout"
    val response = chain.filterIsInstance<RestClientResponseException>().firstOrNull()
    if (response != null) {
        return when (response.statusCode.value()) {
            401, 403 -> "auth"
            429 -> "busy"
            502, 503, 504 -> "unavailable"
            else -> "error"
        }
    }
    if (chain.any { it is ResourceAccessException || it is java.io.IOException }) return "unavailable"
    return "error"
}

/**
 * Operational measurements with bounded labels and no request or result content. Names and labels
 * are used by .nais/alerts.yaml and the dashboards; rename them together.
 */
@Component
class Metrics(private val registry: MeterRegistry) {
    private val inflight = OPERATIONS.associateWith { AtomicInteger() }
    private val counters = ConcurrentHashMap<Pair<String, String>, Counter>()
    private val durations = ConcurrentHashMap<String, Timer>()

    /** Registered at startup, so the retry alert also sees the first retry after a restart. */
    private val speechRetries =
        Counter.builder("transkriberit.speech.retries").description("Scheduled speech retries").register(registry)

    val httpInflight = AtomicInteger()
    val summaryQueued = AtomicInteger()

    /** Epoch milliseconds of the oldest waiting summary job, or zero. */
    val summaryOldestQueued = AtomicLong()

    init {
        Gauge.builder("transkriberit.http.inflight", httpInflight) { it.get().toDouble() }
            .description("Responses in progress").register(registry)
        for (operation in OPERATIONS) {
            Gauge.builder("transkriberit.operations.inflight", inflight.getValue(operation)) { it.get().toDouble() }
                .description("Active operations").tag("operation", operation).register(registry)
            OUTCOMES.forEach { counter(operation, it) }
            duration(operation)
        }
        Gauge.builder("transkriberit.summary.queued", summaryQueued) { it.get().toDouble() }
            .description("Summary jobs waiting for a slot").register(registry)
        Gauge.builder("transkriberit.summary.oldest.queued.timestamp", summaryOldestQueued) { it.get() / 1000.0 }
            .description("Submission time of oldest waiting summary; zero when empty").baseUnit("seconds").register(registry)
    }

    fun record(operation: String, result: String, elapsed: Duration) {
        require(operation in OPERATIONS && result in OUTCOMES) { "Unsupported operational metric label" }
        counter(operation, result).increment()
        duration(operation).record(if (elapsed.isNegative) Duration.ZERO else elapsed)
    }

    /** Measures [block]; [State.outcome] may override the outcome, for example "busy" without an exception. */
    fun <T> track(operation: String, block: (State) -> T): T {
        require(operation in OPERATIONS) { "Unsupported operational metric label" }
        val started = System.nanoTime()
        val state = State()
        val active = inflight.getValue(operation)
        active.incrementAndGet()
        var result = "ok"
        try {
            return block(state).also { result = state.outcome ?: "ok" }
        } catch (exception: Throwable) {
            result = state.outcome ?: outcome(exception)
            throw exception
        } finally {
            active.decrementAndGet()
            record(operation, result, Duration.ofNanos(System.nanoTime() - started))
        }
    }

    fun httpResponse(method: String, route: String, status: Int, elapsed: Duration) {
        Counter.builder("transkriberit.http.requests").description("Completed HTTP responses")
            .tags("method", method, "route", route, "status", status.toString()).register(registry).increment()
        Timer.builder("transkriberit.http.duration").description("HTTP response duration")
            .tags("method", method, "route", route).serviceLevelObjectives(*SLOS)
            .register(registry).record(elapsed)
    }

    fun uiAction(action: String) =
        Counter.builder("transkriberit.ui.actions").description("Tracked button presses").tag("action", action)
            .register(registry).increment()

    fun recordingElapsed(seconds: Double) =
        DistributionSummary.builder("transkriberit.recording.elapsed").description("Elapsed microphone session on stop")
            .baseUnit("seconds").serviceLevelObjectives(30.0, 60.0, 300.0, 900.0, 1800.0, 3600.0, 7200.0, 10800.0)
            .register(registry).record(seconds)

    fun speechRetry() = speechRetries.increment()

    fun summaryQueueWait(elapsed: Duration) =
        Timer.builder("transkriberit.summary.queue.wait").description("Wait before processing or cancellation")
            .serviceLevelObjectives(*SLOS).register(registry).record(elapsed)

    fun summaryRejected() =
        Counter.builder("transkriberit.summary.rejected").description("Summary submissions rejected at capacity")
            .register(registry).increment()

    private fun counter(operation: String, result: String) = counters.getOrPut(operation to result) {
        Counter.builder("transkriberit.operations").description("Operational outcomes")
            .tags("operation", operation, "outcome", result).register(registry)
    }

    private fun duration(operation: String) = durations.getOrPut(operation) {
        Timer.builder("transkriberit.operation.duration").description("Operational processing duration")
            .tag("operation", operation).serviceLevelObjectives(*SLOS).register(registry)
    }

    class State {
        var outcome: String? = null
    }

    private companion object {
        val SLOS: Array<Duration> = BUCKETS.map { Duration.ofNanos((it * 1_000_000_000).toLong()) }.toTypedArray()
    }
}
