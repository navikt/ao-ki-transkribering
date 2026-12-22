package no.nav.transkriberit.transcription

import no.nav.transkriberit.config.Settings
import no.nav.transkriberit.diagnostics.Diagnostics
import no.nav.transkriberit.metrics.Metrics
import no.nav.transkriberit.modelapi.ModelApiAuth
import org.springframework.core.io.ByteArrayResource
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.util.LinkedMultiValueMap
import org.springframework.stereotype.Component
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientResponseException
import org.springframework.web.client.body
import java.net.http.HttpClient
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

/** Diarization is unstable on short windows (4 speakers on a 3-voice clip at 15 s, stable from 20 s). */
private const val UPLOAD_SECTION_S = 30
private const val OPENAI_AUDIO_PATH = "/v1/audio/transcriptions"

interface TranscriptionClient {
    /** Transcribes an uploaded file; [onProgress] receives job fields such as `behandlet_lyd_s`. */
    fun transcribeFile(file: Path, speakers: Int, model: String?, onProgress: (Map<String, Any?>) -> Unit = {}): Transcript

    fun transcribePcm(pcm: FloatArray, sessionId: String?, chunkStartS: Double, model: String?, speakers: Int): Transcript
}

/** Calls the speech service as shared/services/transkripsjon_client.py does, with the same retries. */
@Component
class HttpTranscriptionClient(
    private val settings: Settings,
    private val auth: ModelApiAuth,
    private val metrics: Metrics,
    private val sleep: (Long) -> Unit = Thread::sleep,
) : TranscriptionClient {
    private val openAi = settings.transcriptionApiPath.trimEnd('/').endsWith(OPENAI_AUDIO_PATH)

    override fun transcribeFile(file: Path, speakers: Int, model: String?, onProgress: (Map<String, Any?>) -> Unit): Transcript {
        if (!openAi) {
            return call(file.fileName.toString(), Files.readAllBytes(file), speakers, model, null, 0.0, Duration.ofSeconds(600))
        }
        val collector = SegmentCollector()
        val sessionId = UUID.randomUUID().toString()
        val texts = mutableListOf<String>()
        val segments = mutableListOf<Segment>()
        val warnings = linkedSetOf<String>()
        AudioDecoder.decoded(file) { audio ->
            val total = audio.frames
            Diagnostics.event("upload.audio_prepared", "audio_seconds" to round(total.toDouble() / SAMPLE_RATE, 3))
            onProgress(mapOf("fase" to "transkriberer", "lyd_varighet_s" to total.toDouble() / SAMPLE_RATE, "behandlet_lyd_s" to 0))
            var start = 0
            while (start < total) {
                val pcm = audio.read(start, UPLOAD_SECTION_S * SAMPLE_RATE)
                val end = start + pcm.size
                val result = call(
                    "segment.wav", wav(pcm), speakers, model, sessionId, start.toDouble() / SAMPLE_RATE, Duration.ofSeconds(60),
                )
                warnings += result.advarsler
                val overlap = if (start != 0) 1.0 else 0.0
                collector.add(result, AudioChunk(pcm.size, start.toDouble() / SAMPLE_RATE, overlap))?.let {
                    texts += it.tekst
                    segments += it.segmenter
                }
                Diagnostics.event("upload.section_processed",
                    "start_sample" to start, "end_sample" to end, "total_samples" to total)
                onProgress(mapOf("behandlet_lyd_s" to end.toDouble() / SAMPLE_RATE))
                if (end == total) break
                start = end - SAMPLE_RATE
            }
        }
        return Transcript(texts.joinToString(" "), segments, warnings.toList())
    }

    override fun transcribePcm(pcm: FloatArray, sessionId: String?, chunkStartS: Double, model: String?, speakers: Int) =
        call("segment.wav", wav(pcm), speakers, model, sessionId, chunkStartS, Duration.ofSeconds(60))

    private fun call(
        filename: String, content: ByteArray, speakers: Int, model: String?, sessionId: String?, chunkStartS: Double,
        readTimeout: Duration,
    ): Transcript = metrics.track("speech_request") {
        val url = settings.transcriptionServiceUrl.trimEnd('/') + settings.transcriptionApiPath
        val body = LinkedMultiValueMap<String, Any>().apply {
            val audio = object : ByteArrayResource(content) {
                override fun getFilename() = filename
            }
            val audioHeaders = HttpHeaders().apply { contentType = MediaType.parseMediaType("audio/wav") }
            add(if (openAi) "file" else "lydfil", HttpEntity(audio, audioHeaders))
            if (openAi) {
                add("model", model ?: settings.transcriptionModel)
                add("response_format", "verbose_json")
                add("language", "no")
                add("n_talere", speakers.toString())
                if (sessionId != null && settings.remoteDiarizationModel.isNotEmpty()) {
                    add("session_id", sessionId)
                    add("chunk_start", chunkStartS.toString())
                }
            } else {
                add("n_talere", speakers.toString())
            }
        }
        val client = client(readTimeout)
        // Retry the same audio, never move on to the next chunk after a temporary failure.
        for (attempt in 1..3) {
            val started = System.nanoTime()
            Diagnostics.event("model.transcription_attempt", "attempt" to attempt, "chunk_start_s" to chunkStartS)
            try {
                val payload = client.post().uri(url)
                    .headers { headers ->
                        if (settings.transcriptionApiKey.isNotEmpty()) headers.setBearerAuth(settings.transcriptionApiKey)
                        auth.headers(url).forEach(headers::set)
                    }
                    .contentType(MediaType.MULTIPART_FORM_DATA).body(body)
                    .retrieve().body<Map<String, Any?>>().orEmpty()
                val result = normalizeTranscript(payload)
                Diagnostics.event("model.transcription_succeeded", "attempt" to attempt,
                    "elapsed_s" to elapsed(started), "status" to 200,
                    "characters" to result.tekst.length, "segments" to result.segmenter.size)
                return@track result
            } catch (exception: Exception) {
                val status = (exception as? RestClientResponseException)?.statusCode?.value()
                val transient = exception is ResourceAccessException || (status != null && status in RETRYABLE)
                if (exception is ResourceAccessException || exception is RestClientResponseException) {
                    Diagnostics.failure("model.transcription_attempt_failed", exception, "attempt" to attempt,
                        "elapsed_s" to elapsed(started), "status" to status)
                } else {
                    Diagnostics.failure("model.transcription_failed", exception, "attempt" to attempt,
                        "elapsed_s" to elapsed(started))
                }
                if (!transient || attempt == 3) throw exception
                metrics.speechRetry()
                sleep(1000L shl (attempt - 1))
            }
        }
        error("unreachable")
    }

    private fun elapsed(started: Long) = round((System.nanoTime() - started) / 1e9, 3)

    private fun client(readTimeout: Duration) = RestClient.builder()
        .requestFactory(JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()).apply {
            setReadTimeout(readTimeout)
        })
        .build()

    private companion object {
        val RETRYABLE = setOf(429, 502, 503, 504)
    }
}
