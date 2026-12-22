package no.nav.transkriberit.transcription

import no.nav.transkriberit.config.ModelSelection
import no.nav.transkriberit.config.Settings
import no.nav.transkriberit.diagnostics.Diagnostics
import no.nav.transkriberit.metrics.Metrics
import no.nav.transkriberit.web.ApiException
import org.springframework.beans.factory.DisposableBean
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RequestPart
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestClientResponseException
import org.springframework.web.multipart.MultipartFile
import java.net.SocketTimeoutException
import java.net.http.HttpTimeoutException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.Executors

private const val GENERIC_FAILURE = "Transkriberingen feilet. Prøv igjen."

/** Maps a failure to the stored error code and a message that is safe to show (frontend/routes/transkripsjon.py). */
fun uploadError(exception: Throwable): Pair<String, String> {
    if (exception is AudioFileException) return "audio_invalid" to exception.message.orEmpty()
    if (exception is RestClientResponseException) {
        val unavailable = "model_unavailable" to "Transkripsjonsmodellen er ikke tilgjengelig nå. Prøv igjen senere."
        when (exception.statusCode.value()) {
            400 -> return "audio_rejected" to "Modell-API-et avviste lydfilen. Kontroller at filen kan spilles av."
            401 -> return "model_auth" to "Modell-API-et mangler gyldig autentisering."
            403 -> return "model_auth" to "Modell-API-et mangler gyldig autentisering eller tilgang."
            404 -> return "model_missing" to "Transkripsjonsmodellen er ikke tilgjengelig."
            413 -> return "audio_too_large" to "Lydfilen eller en lyddel er for stor for modell-API-et."
            429 -> return "model_busy" to "Transkripsjonsmodellen har full kø. Prøv igjen om litt."
            502, 503 -> return unavailable
            504 -> return "model_timeout" to "Transkripsjonsmodellen brukte for lang tid. Prøv igjen."
        }
    }
    if (exception is ResourceAccessException) {
        val timeout = generateSequence(exception as Throwable) { it.cause }
            .any { it is HttpTimeoutException || it is SocketTimeoutException }
        return if (timeout) "model_timeout" to "Transkripsjonsmodellen brukte for lang tid. Prøv igjen."
        else "model_connection" to "Kan ikke nå transkripsjonsmodellen. Prøv igjen senere."
    }
    return "transcription_failed" to GENERIC_FAILURE
}

@RestController
class BatchTranscriptionController(
    private val settings: Settings,
    private val jobs: JobStore,
    private val client: TranscriptionClient,
    private val metrics: Metrics,
) : DisposableBean {
    private val executor = Executors.newVirtualThreadPerTaskExecutor()

    @PostMapping("/api/transkriber")
    fun start(
        @RequestPart("lydfil") lydfil: MultipartFile,
        @RequestParam("n_talere", defaultValue = "0") speakers: Int,
        @RequestParam("modell", required = false) modell: String?,
    ): Map<String, String> {
        val model = try {
            ModelSelection.resolve(modell, ModelSelection.transcriptionModels(settings.transcriptionModel))
        } catch (exception: IllegalArgumentException) {
            throw ApiException(HttpStatus.UNPROCESSABLE_CONTENT, exception.message.orEmpty())
        }
        val suffix = (lydfil.originalFilename ?: "opptak.webm").substringAfterLast('/')
            .let { name -> name.lastIndexOf('.').takeIf { it > 0 }?.let { name.substring(it) } }
            ?.takeIf { SUFFIX.matches(it) } ?: ".webm"
        val id = jobs.create()
        val audio = jobs.workDir.resolve("$id$suffix")
        Files.createFile(audio, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        lydfil.inputStream.use { input -> Files.newOutputStream(audio).use { input.transferTo(it) } }
        Diagnostics.event("upload.received", "job_id" to id, "bytes" to Files.size(audio))
        executor.execute { run(id, audio, speakers, model) }
        return mapOf("jobb_id" to id)
    }

    private fun run(id: String, audio: Path, speakers: Int, model: String) = Diagnostics.withRecording(id) {
        jobs.transcribing(id, model)
        val started = System.nanoTime()
        try {
            Diagnostics.event("upload.transcription_started", "job_id" to id, "bytes" to Files.size(audio))
            val result = metrics.track("transcription_upload") {
                client.transcribeFile(audio, speakers, model) { jobs.update(id, it) }
            }
            jobs.done(id, result)
            Diagnostics.event("upload.transcription_completed",
                "job_id" to id, "elapsed_s" to elapsed(started), "segments" to result.segmenter.size,
            )
        } catch (exception: Throwable) {
            val (code, message) = uploadError(exception)
            Diagnostics.failure("upload.transcription_failed", exception, "job_id" to id, "error_code" to code,
                "status" to (exception as? RestClientResponseException)?.statusCode?.value(), "elapsed_s" to elapsed(started))
            jobs.failed(id, message, code)
        } finally {
            Files.deleteIfExists(audio)
        }
    }

    @GetMapping("/api/status/{jobb_id}")
    fun status(@PathVariable("jobb_id") id: String): Map<String, Any?> {
        val data = jobs.read(id) ?: throw ApiException(HttpStatus.NOT_FOUND, "Ukjent jobb-ID")
        val answer = linkedMapOf<String, Any?>("jobb_id" to id, "status" to data["status"])
        if (data["status"] == "feil") {
            answer["feilmelding"] = if (data["feilkode"] != null) data["feilmelding"] else GENERIC_FAILURE
        }
        val startedS = data["start_tid"] as Double?
        if (data["status"] == "transkriberer" && startedS != null) {
            val elapsed = System.currentTimeMillis() / 1000.0 - startedS
            answer["elapsed_s"] = round(elapsed, 1)
            answer["fase"] = data["fase"] ?: "transkriberer"
            val audioS = (data["lyd_varighet_s"] as Number?)?.toDouble()
            val processed = (data["behandlet_lyd_s"] as Number?)?.toDouble()
            // Every remote job reports processed audio together with the duration, so the worker's
            // speed-based estimate in Python is never reached here.
            if (audioS != null && audioS != 0.0 && processed != null) {
                answer["lyd_varighet_s"] = round(audioS, 1)
                answer["fremdrift"] = round(0.95 * minOf(processed / audioS, 1.0), 3)
                if (processed != 0.0) answer["estimert_total_s"] = round(elapsed * audioS / processed, 1)
            }
        }
        return answer
    }

    @GetMapping("/api/resultat/{jobb_id}")
    fun result(@PathVariable("jobb_id") id: String): Map<String, Any?> {
        val data = jobs.read(id) ?: throw ApiException(HttpStatus.NOT_FOUND, "Ukjent jobb-ID")
        when (data["status"]) {
            "feil" -> throw ApiException(HttpStatus.INTERNAL_SERVER_ERROR, data["feilmelding"] as String? ?: "Ukjent feil")
            "ferdig" -> {}
            else -> throw ApiException(HttpStatus.CONFLICT, "Jobb ikke ferdig (status: ${data["status"]})")
        }
        return buildMap {
            put("jobb_id", id)
            put("tekst", data["tekst"])
            put("segmenter", data["segmenter"])
            data["advarsler"]?.let { put("advarsler", it) }
        }
    }

    override fun destroy() = executor.close()

    private fun elapsed(started: Long) = round((System.nanoTime() - started) / 1e9, 3)

    private companion object {
        val SUFFIX = Regex("\\.[A-Za-z0-9]{1,10}")
    }
}
