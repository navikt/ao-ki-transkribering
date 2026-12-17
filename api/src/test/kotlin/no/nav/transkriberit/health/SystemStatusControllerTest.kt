package no.nav.transkriberit.health

import no.nav.transkriberit.config.Settings
import no.nav.transkriberit.modelapi.ModelApi
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.HttpServerErrorException
import org.springframework.web.client.ResourceAccessException
import java.io.IOException
import java.net.ConnectException
import java.net.http.HttpTimeoutException
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class SystemStatusControllerTest {

    private fun status(env: Map<String, String> = emptyMap(), models: () -> List<String>) =
        SystemStatusController(Settings.from(env::get), ModelApi(models)).status()

    @Test
    fun `available models give ok, and remote diarization follows transcription`() {
        val result = status(mapOf("REMOTE_DIARIZATION_MODEL" to "pyannote")) { listOf("borealis-4b", "nb-whisper-large") }

        assertEquals("ok", result.getValue("llm")["status"])
        assertEquals("ok", result.getValue("transcription")["status"])
        assertFalse("message" in result.getValue("transcription"))
        assertEquals(listOf("borealis-4b", "nb-whisper-large"), result.getValue("llm")["available_models"])
        assertEquals(mapOf("status" to "ok", "model" to "pyannote"), result.getValue("diarization"))
    }

    @Test
    fun `missing models are reported per section, and diarization without a remote model is degraded`() {
        val result = status { listOf("other") }

        assertEquals("missing_model", result.getValue("llm")["status"])
        assertEquals("Konfigurert LLM-modell mangler: borealis-4b", result.getValue("llm")["message"])
        assertEquals("Konfigurert transkripsjonsmodell mangler: nb-whisper-large", result.getValue("transcription")["message"])
        assertEquals("degraded", result.getValue("diarization")["status"])
    }

    @Test
    fun `a model API failure marks both llm and transcription with a safe message`() {
        val result = status { throw ResourceAccessException("secret detail", ConnectException("refused")) }

        for (section in listOf("llm", "transcription")) {
            assertEquals("unavailable", result.getValue(section)["status"])
            assertEquals("Kan ikke nå modell-API-et", result.getValue(section)["message"])
        }
        assertFalse("available_models" in result.getValue("llm"))
    }

    @Test
    fun `errors map to the same statuses and messages as the Python API`() {
        val cases = mapOf(
            ResourceAccessException("x", HttpTimeoutException("slow")) to ("unavailable" to "Modell-API-et svarer ikke innen fristen"),
            HttpClientErrorException(HttpStatus.UNAUTHORIZED) to ("unauthorized" to "Modell-API-et mangler gyldig autentisering"),
            HttpClientErrorException(HttpStatus.FORBIDDEN) to ("unauthorized" to "Modell-API-et mangler gyldig autentisering"),
            HttpClientErrorException(HttpStatus.TOO_MANY_REQUESTS) to ("unavailable" to "Modellkapasitet er ikke tilgjengelig nå"),
            HttpServerErrorException(HttpStatus.SERVICE_UNAVAILABLE) to ("unavailable" to "Modellkapasitet er ikke tilgjengelig nå"),
            HttpServerErrorException(HttpStatus.BAD_GATEWAY) to ("unavailable" to "Modell-API-et svarte med HTTP 502"),
            ResourceAccessException("x", IOException("other")) to ("unavailable" to "Modellstatus kunne ikke sjekkes"),
            IllegalStateException("x") to ("unavailable" to "Modellstatus kunne ikke sjekkes"),
        )
        cases.forEach { (exception, expected) -> assertEquals(expected, modelApiError(exception), exception.toString()) }
    }
}
