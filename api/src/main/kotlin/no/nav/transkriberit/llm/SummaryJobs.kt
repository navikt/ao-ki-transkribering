package no.nav.transkriberit.llm

import no.nav.transkriberit.config.Settings
import no.nav.transkriberit.diagnostics.Diagnostics
import no.nav.transkriberit.metrics.Metrics
import no.nav.transkriberit.observability.LlmObservability
import no.nav.transkriberit.web.ApiException
import org.springframework.beans.factory.DisposableBean
import org.springframework.http.HttpStatus
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.Semaphore

/**
 * Summary generation belongs to a job, independently of browser connections (frontend/summary_jobs.py).
 * Jobs live in memory: a restart loses them, and the web app then asks the user to start again.
 */
@Component
class SummaryJobs(private val settings: Settings, private val metrics: Metrics, private val observability: LlmObservability) :
    DisposableBean {
    private class Job(@Volatile var data: Map<String, Any?>, @Volatile var updatedMs: Long)

    private val jobs = ConcurrentHashMap<String, Job>()
    private val tasks = ConcurrentHashMap<String, Future<*>>()
    private val waiting = ConcurrentHashMap<String, Pair<Long, Long>>()
    private val semaphore = Semaphore(CONCURRENCY, true)
    private val executor = Executors.newVirtualThreadPerTaskExecutor()

    private fun update(key: String, values: Map<String, Any?>) {
        jobs.computeIfPresent(key) { _, job -> Job(job.data + values, System.currentTimeMillis()) }
    }

    private fun dequeue(key: String): Boolean {
        val queued = waiting.remove(key)
        if (queued != null) {
            metrics.summaryQueued.decrementAndGet()
            metrics.summaryQueueWait(Duration.ofNanos(System.nanoTime() - queued.first))
        }
        metrics.summaryOldestQueued.set(waiting.values.minOfOrNull { it.second } ?: 0)
        return queued != null
    }

    /** The full job record, including metadata hidden from [status]. */
    fun read(key: String, owner: String): Map<String, Any?> {
        val data = jobs[key]?.data
            ?: throw ApiException(HttpStatus.NOT_FOUND, "Genereringsjobben finnes ikke lenger. Start genereringen på nytt.")
        if (data["kind"] != "llm" || data["owner"] != owner) throw ApiException(HttpStatus.NOT_FOUND, "Ukjent genereringsjobb")
        return data
    }

    fun status(key: String, owner: String): Map<String, Any?> {
        var data = read(key, owner)
        if (data["status"] !in TERMINAL && !tasks.containsKey(key)) {
            update(key, mapOf("status" to "feil", "melding" to "Genereringen ble avbrutt ved en omstart. Start den på nytt."))
            data = jobs.getValue(key).data
        }
        return data.filterKeys { it in VISIBLE }
    }

    @Synchronized
    fun submit(
        key: String, owner: String, fingerprint: String, metadata: Map<String, Any?>,
        generate: (Emit) -> Unit, errorMessage: (Throwable) -> String,
    ): Map<String, Any?> {
        if (jobs.containsKey(key)) {
            val data = read(key, owner)
            if (data["fingerprint"] != fingerprint) throw ApiException(HttpStatus.CONFLICT, "Jobb-ID er allerede brukt for en annen forespørsel")
            return status(key, owner)
        }
        if (tasks.size >= CAPACITY) {
            metrics.summaryRejected()
            throw ApiException(HttpStatus.TOO_MANY_REQUESTS, "Køen for referater er full. Prøv igjen om litt.")
        }
        jobs[key] = Job(metadata + mapOf(
            "kind" to "llm", "owner" to owner, "fingerprint" to fingerprint,
            "jobb_id" to key, "status" to "venter", "melding" to "Venter på ledig kapasitet …",
        ), System.currentTimeMillis())
        waiting[key] = System.nanoTime() to System.currentTimeMillis()
        metrics.summaryQueued.incrementAndGet()
        metrics.summaryOldestQueued.set(waiting.values.minOf { it.second })
        val meeting = Diagnostics.currentMeeting()
        // Registered before it starts, so a fast job cannot finish before it is tracked.
        val task = FutureTask { Diagnostics.withMeeting(meeting) { run(key, generate, errorMessage) } }
        tasks[key] = task
        executor.execute(task)
        Diagnostics.event("llm.job_submitted", "job_id" to key, "pending" to tasks.size)
        return status(key, owner)
    }

    private fun run(key: String, generate: (Emit) -> Unit, errorMessage: (Throwable) -> String) {
        val started = System.nanoTime()
        fun elapsed() = Math.round((System.nanoTime() - started) / 1e6) / 1000.0
        var cancelled = false
        try {
            semaphore.acquire()
            try {
                dequeue(key)
                val scenario = jobs[key]?.data?.get("scenario")?.toString()
                metrics.track("summary_job") { observability.track("summary", template = scenario) { observation ->
                    update(key, mapOf("trace_id" to observation.traceId))
                    update(key, mapOf("status" to "genererer", "melding" to "Genererer …"))
                    Diagnostics.event("llm.job_started", "job_id" to key)
                    var done = false
                    generate { event ->
                        if (Thread.currentThread().isInterrupted) throw InterruptedException()
                        when (event) {
                            is SummaryEvent.Progress -> {
                                update(key, mapOf("melding" to event.melding))
                                Diagnostics.event("llm.job_progress", "job_id" to key)
                            }
                            is SummaryEvent.Done -> if (!done) {
                                done = true
                                update(key, mapOf("status" to "ferdig", "tekst" to event.tekst, "melding" to "Ferdig",
                                    "advarsler" to (event.advarsler ?: emptyList()), "elapsed_s" to elapsed()))
                                Diagnostics.event("llm.job_completed", "job_id" to key, "characters" to Py.len(event.tekst),
                                    "elapsed_s" to elapsed())
                            }
                        }
                    }
                    check(done) { "Generation ended without a result" }
                } }
            } finally {
                semaphore.release()
            }
        } catch (_: InterruptedException) {
            cancelled = true
            update(key, mapOf("status" to "feil", "melding" to "Genereringen ble avbrutt ved en omstart."))
            Diagnostics.event("llm.job_cancelled", "job_id" to key)
        } catch (exception: Throwable) {
            Diagnostics.failure("llm.job_failed", exception, "job_id" to key, "elapsed_s" to elapsed())
            update(key, mapOf("status" to "feil", "melding" to errorMessage(exception)))
        } finally {
            tasks.remove(key)
            // A job cancelled while it waited for a slot never reached the measured section.
            if (dequeue(key)) metrics.record("summary_job", if (cancelled) "cancelled" else "error", Duration.ZERO)
        }
    }

    @Scheduled(fixedDelay = 300_000, initialDelay = 300_000)
    fun cleanup(): Int {
        val cutoff = System.currentTimeMillis() - settings.jobRetentionSeconds * 1000
        val expired = jobs.filter { (_, job) -> job.updatedMs < cutoff && job.data["status"] in TERMINAL }.keys
        expired.forEach(jobs::remove)
        return expired.size
    }

    override fun destroy() {
        tasks.values.forEach { it.cancel(true) }
        executor.close()
    }

    private companion object {
        const val CONCURRENCY = 2
        const val CAPACITY = 16
        val TERMINAL = setOf("ferdig", "feil")
        val VISIBLE = setOf("jobb_id", "status", "melding", "tekst", "modell", "handling", "scenario", "advarsler", "prompt")
    }
}
