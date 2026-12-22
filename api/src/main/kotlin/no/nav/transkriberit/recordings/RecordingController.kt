package no.nav.transkriberit.recordings

import jakarta.servlet.http.HttpServletRequest
import no.nav.transkriberit.config.ModelSelection
import no.nav.transkriberit.config.Settings
import no.nav.transkriberit.diagnostics.Diagnostics
import no.nav.transkriberit.metrics.Metrics
import no.nav.transkriberit.transcription.AudioChunk
import no.nav.transkriberit.transcription.SAMPLE_RATE
import no.nav.transkriberit.transcription.SegmentCollector
import no.nav.transkriberit.transcription.TranscriptionClient
import no.nav.transkriberit.web.ApiException
import org.springframework.beans.factory.DisposableBean
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

private const val TTL_MS = 600_000L
private const val MAX_SESSIONS = 64
private const val MAX_SEQUENCE = 2200
private const val MAX_BYTES = 15 * SAMPLE_RATE * 4
private const val MAX_START_SAMPLE = SAMPLE_RATE.toLong() * 8 * 3600

/**
 * Retryable, sample-addressed live audio (frontend/routes/recordings.py). No server-side audio archive:
 * a session keeps only the last chunk's digest and response.
 */
@RestController
class RecordingController(
    private val settings: Settings,
    private val client: TranscriptionClient,
    private val metrics: Metrics,
) : DisposableBean {
    private class Session(val model: String, val speakers: Int, var sequence: Int, var end: Long) {
        var touchedMs = System.currentTimeMillis()
        var digest = ""
        var task: CompletableFuture<Map<String, Any?>>? = null
        var result: Map<String, Any?>? = null
        val collector = SegmentCollector()
    }

    private val sessions = LinkedHashMap<String, Session>()
    private val executor = Executors.newVirtualThreadPerTaskExecutor()

    @PostMapping("/api/recordings/{key}/chunks/{sequence}")
    fun upload(
        @PathVariable key: String,
        @PathVariable sequence: Int,
        @RequestParam("start_sample") startSample: Long,
        @RequestParam(required = false) modell: String?,
        @RequestParam(defaultValue = "2") talere: Int,
        request: HttpServletRequest,
    ): Map<String, Any?> {
        val id = runCatching { UUID.fromString(key).toString() }.getOrNull() ?: invalid("Invalid recording key")
        if (startSample !in 0..MAX_START_SAMPLE) invalid("Invalid start_sample")
        if (talere !in 0..4) invalid("Invalid talere")
        val model = try {
            ModelSelection.resolve(modell, ModelSelection.transcriptionModels(settings.transcriptionModel))
        } catch (exception: IllegalArgumentException) {
            invalid(exception.message.orEmpty())
        }
        if (sequence !in 0..MAX_SEQUENCE) invalid("Invalid sequence")
        val raw = request.inputStream.readNBytes(MAX_BYTES + 1)
        if (raw.size > MAX_BYTES) throw ApiException(HttpStatus.CONTENT_TOO_LARGE, "Chunk exceeds 15 seconds")
        val pcm = pcm(raw) ?: invalid("Invalid PCM")
        val digest = MessageDigest.getInstance("SHA-256").run {
            update(startSample.toString().toByteArray())
            HexFormat.of().formatHex(digest(raw))
        }

        val task = synchronized(sessions) {
            cleanup()
            val session = sessions[id] ?: run {
                if (sessions.size >= MAX_SESSIONS) throw ApiException(HttpStatus.TOO_MANY_REQUESTS, "Recording capacity reached")
                // The browser keeps processed results; after a restart it resumes at its first unfinished
                // chunk. Speaker continuity may reset in that case.
                Session(model, talere, sequence - 1, startSample).also { sessions[id] = it }
            }
            if (session.model != model) throw ApiException(HttpStatus.CONFLICT, "Modellen kan ikke endres under et opptak")
            session.touchedMs = System.currentTimeMillis()
            val running = session.task?.takeUnless { it.isDone }
            when {
                running != null -> {
                    if (sequence != session.sequence + 1 || digest != session.digest) {
                        throw ApiException(HttpStatus.CONFLICT, "Another chunk is processing")
                    }
                    running
                }
                sequence == session.sequence -> {
                    if (digest != session.digest) throw ApiException(HttpStatus.CONFLICT, "Chunk identity conflict")
                    return session.result!!
                }
                else -> {
                    if (sequence != session.sequence + 1 || startSample !in maxOf(0, session.end - SAMPLE_RATE)..session.end) {
                        throw ApiException(HttpStatus.CONFLICT, "Non-contiguous timeline")
                    }
                    session.digest = digest
                    Diagnostics.event("recording.chunk_received", "recording_id" to id, "sequence" to sequence,
                        "start_sample" to startSample, "samples" to pcm.size)
                    // A disconnected HTTP client must not cancel inference or lose its result.
                    CompletableFuture.supplyAsync({ process(session, id, sequence, startSample, pcm) }, executor)
                        .also { session.task = it }
                }
            }
        }
        return try {
            task.get()
        } catch (_: ExecutionException) {
            throw ApiException(HttpStatus.SERVICE_UNAVAILABLE, "Chunk processing failed; retry the same chunk")
        }
    }

    private fun process(session: Session, id: String, sequence: Int, start: Long, pcm: FloatArray) =
        Diagnostics.withRecording(id) {
            try {
                metrics.track("recording_chunk") {
                    val reply = client.transcribePcm(pcm, id, start.toDouble() / SAMPLE_RATE, session.model, session.speakers)
                    val overlap = maxOf(0, session.end - start).toDouble() / SAMPLE_RATE
                    val merged = session.collector.add(reply, AudioChunk(pcm.size, start.toDouble() / SAMPLE_RATE, overlap))
                    val end = start + pcm.size
                    val result = mapOf<String, Any?>(
                        "type" to "segment", "sequence" to sequence, "start_sample" to start, "end_sample" to end,
                        "state" to "processed", "tekst" to (merged?.tekst ?: ""), "segmenter" to (merged?.segmenter ?: emptyList()),
                    )
                    synchronized(sessions) {
                        session.end = end
                        session.sequence = sequence
                        session.result = result
                    }
                    Diagnostics.event("recording.chunk_processed", "sequence" to sequence, "start_sample" to start, "end_sample" to end)
                    result
                }
            } catch (exception: Throwable) {
                Diagnostics.failure("recording.chunk_failed", exception, "sequence" to sequence)
                throw exception
            } finally {
                synchronized(sessions) { session.touchedMs = System.currentTimeMillis() }
            }
        }

    private fun cleanup() {
        val now = System.currentTimeMillis()
        sessions.entries.removeIf { (_, session) -> now - session.touchedMs > TTL_MS && session.task?.isDone != false }
    }

    private fun pcm(raw: ByteArray): FloatArray? {
        if (raw.isEmpty() || raw.size % 4 != 0) return null
        val floats = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        return FloatArray(floats.remaining()) { floats.get(it) }.takeIf { samples -> samples.all(Float::isFinite) }
    }

    private fun invalid(detail: String): Nothing = throw ApiException(HttpStatus.UNPROCESSABLE_CONTENT, detail)

    override fun destroy() = executor.close()
}
