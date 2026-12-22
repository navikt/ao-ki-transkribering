package no.nav.transkriberit.transcription

import no.nav.transkriberit.config.Settings
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Batch transcription job state, in memory. Prod runs a single replica, so this keeps the behaviour of
 * the file-backed store in shared/services/jobs.py. Uploaded audio lives in [workDir] until processed.
 */
@Component
class JobStore(private val settings: Settings) {
    private class Job(@Volatile var data: Map<String, Any?>, @Volatile var updatedMs: Long)

    private val jobs = ConcurrentHashMap<String, Job>()
    private val clock: () -> Long = System::currentTimeMillis

    val workDir: Path = Files.createTempDirectory(
        "transkriberit-jobs-", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")),
    )

    fun create(): String = UUID.randomUUID().toString().also { write(it, mapOf("status" to "venter")) }

    /** The job's fields, or null for unknown or malformed ids. */
    fun read(id: String): Map<String, Any?>? = canonical(id)?.let { jobs[it]?.data }

    fun write(id: String, data: Map<String, Any?>) {
        jobs[id] = Job(data, clock())
    }

    fun update(id: String, values: Map<String, Any?>) {
        jobs.computeIfPresent(id) { _, job -> Job(job.data + values, clock()) }
    }

    fun transcribing(id: String, model: String) = write(id, mapOf(
        "status" to "transkriberer", "fase" to "konverterer", "start_tid" to clock() / 1000.0,
        "modell_id" to model, "enhet" to "remote", "lyd_varighet_s" to null,
    ))

    fun done(id: String, result: Transcript) = write(id, buildMap {
        put("status", "ferdig")
        put("tekst", result.tekst)
        put("segmenter", result.segmenter)
        if (result.advarsler.isNotEmpty()) put("advarsler", result.advarsler)
    })

    fun failed(id: String, message: String, code: String?) = write(id, buildMap {
        put("status", "feil")
        put("feilmelding", message)
        if (code != null) put("feilkode", code)
    })

    /** Expires finished jobs; jobs still waiting or running are kept. */
    @Scheduled(fixedDelay = 300_000, initialDelay = 300_000)
    fun cleanup(): Int {
        val cutoff = clock() - settings.jobRetentionSeconds * 1000
        val expired = jobs.filter { (_, job) -> job.updatedMs < cutoff && job.data["status"] in TERMINAL }.keys
        expired.forEach(jobs::remove)
        return expired.size
    }

    private fun canonical(id: String) =
        runCatching { UUID.fromString(id) }.getOrNull()?.toString()?.takeIf { it == id }

    private companion object {
        val TERMINAL = setOf("ferdig", "feil")
    }
}
