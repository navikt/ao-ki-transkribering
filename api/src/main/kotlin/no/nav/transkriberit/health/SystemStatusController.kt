package no.nav.transkriberit.health

import no.nav.transkriberit.config.ModelSelection
import no.nav.transkriberit.config.Settings
import no.nav.transkriberit.modelapi.ModelApi
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestClientResponseException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.http.HttpTimeoutException

@RestController
class SystemStatusController(private val settings: Settings, private val modelApi: ModelApi) {

    /** Combined status for the API, transcription, LLM and diarization, as shown in the UI footer. */
    @GetMapping("/api/system/status")
    fun status(): Map<String, Map<String, Any?>> {
        val transcription = mutableMapOf<String, Any?>(
            "status" to "ok",
            "backend" to "remote",
            "model" to settings.transcriptionModel,
            "selectable_models" to ModelSelection.transcriptionModels(settings.transcriptionModel),
            "service_url" to settings.transcriptionServiceUrl,
        )
        val llm = mutableMapOf<String, Any?>(
            "status" to "unknown",
            "backend" to settings.llmBackend,
            "model" to settings.llmModel,
            "selectable_models" to ModelSelection.summaryModels(settings.llmBackend, settings.llmModel),
        )
        val diarization = mutableMapOf<String, Any?>("status" to "ok", "model" to settings.ecapaModel)

        val models = try {
            modelApi.models()
        } catch (exception: Exception) {
            val (status, message) = modelApiError(exception)
            listOf(llm, transcription).forEach { it["status"] = status; it["message"] = message }
            null
        }
        if (models != null) {
            llm["available_models"] = models
            transcription["available_models"] = models
            if (settings.llmModel in models) {
                llm["status"] = "ok"
            } else {
                llm["status"] = "missing_model"
                llm["message"] = "Konfigurert LLM-modell mangler: ${settings.llmModel}"
            }
            if (settings.transcriptionModel !in models) {
                transcription["status"] = "missing_model"
                transcription["message"] = "Konfigurert transkripsjonsmodell mangler: ${settings.transcriptionModel}"
            }
        }

        if (settings.remoteDiarizationModel.isNotEmpty()) {
            diarization["model"] = settings.remoteDiarizationModel
            diarization["status"] = transcription["status"]
        } else {
            diarization["status"] = "degraded"
            diarization["message"] = "Ekstern transkripsjon kan ha begrenset talerskille"
        }

        return mapOf("api" to mapOf("status" to "ok"), "transcription" to transcription, "llm" to llm, "diarization" to diarization)
    }
}

/** Maps a model API failure to a status and a message that is safe to show, never the exception text. */
fun modelApiError(exception: Exception): Pair<String, String> {
    if (exception is RestClientResponseException) {
        val status = exception.statusCode.value()
        return when (status) {
            401, 403 -> "unauthorized" to "Modell-API-et mangler gyldig autentisering"
            429, 503 -> "unavailable" to "Modellkapasitet er ikke tilgjengelig nå"
            else -> "unavailable" to "Modell-API-et svarte med HTTP $status"
        }
    }
    if (exception is ResourceAccessException) {
        val causes = generateSequence(exception.cause) { it.cause }.toList()
        if (causes.any { it is HttpTimeoutException || it is SocketTimeoutException }) {
            return "unavailable" to "Modell-API-et svarer ikke innen fristen"
        }
        if (causes.any { it is ConnectException }) return "unavailable" to "Kan ikke nå modell-API-et"
    }
    return "unavailable" to "Modellstatus kunne ikke sjekkes"
}
