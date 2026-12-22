package no.nav.transkriberit.transcription

import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatusCode
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.ResourceAccessException
import java.net.http.HttpTimeoutException
import kotlin.test.assertEquals

class UploadErrorTest {

    private fun status(code: Int) = HttpClientErrorException.create(HttpStatusCode.valueOf(code), "", HttpHeaders(), null, null)

    @Test
    fun `maps model API statuses to error codes`() {
        assertEquals(
            listOf("audio_rejected", "model_auth", "model_missing", "audio_too_large", "model_busy", "model_unavailable", "model_timeout"),
            listOf(400, 401, 404, 413, 429, 503, 504).map { uploadError(status(it)).first },
        )
    }

    @Test
    fun `separates timeouts from connection failures`() {
        assertEquals("model_timeout", uploadError(ResourceAccessException("x", java.io.IOException(HttpTimeoutException("t")))).first)
        assertEquals("model_connection", uploadError(ResourceAccessException("x")).first)
    }

    @Test
    fun `keeps the audio message and hides anything else`() {
        assertEquals("audio_invalid" to "Lydfilen er tom.", uploadError(AudioFileException("Lydfilen er tom.")))
        assertEquals("transcription_failed", uploadError(IllegalStateException("intern detalj")).first)
    }
}
