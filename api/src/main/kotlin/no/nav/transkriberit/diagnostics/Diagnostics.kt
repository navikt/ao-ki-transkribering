package no.nav.transkriberit.diagnostics

import org.slf4j.LoggerFactory
import org.slf4j.event.Level
import tools.jackson.databind.json.JsonMapper

/**
 * Content-free diagnostics as one JSON line per event, in the same shape as shared/diagnostics.py in the speech worker, so
 * the Loki queries keep working. Never pass request bodies, transcripts, tokens or exception messages.
 */
object Diagnostics {
    private val logger = LoggerFactory.getLogger("transkriberit.diagnostics")
    private val mapper = JsonMapper.builder().build()
    private val meetingId = ThreadLocal<String?>()
    private val recordingId = ThreadLocal<String?>()

    private fun now() = java.math.BigDecimal.valueOf(System.currentTimeMillis(), 3)

    fun event(name: String, vararg fields: Pair<String, Any?>) = event(name, Level.INFO, *fields)

    fun event(name: String, level: Level, vararg fields: Pair<String, Any?>) {
        val line = try {
            val body = linkedMapOf<String, Any?>(
                "event" to name,
                "level" to level.name.lowercase(),
                "timestamp" to now(),
                "recording_id" to recordingId.get(),
                "meeting_id" to meetingId.get(),
            )
            fields.forEach { (key, value) -> body[key] = value }
            mapper.writeValueAsString(body)
        } catch (_: Exception) {
            """{"event": "diagnostics.invalid_metadata", "level": "warning", "timestamp": ${now()}}"""
        }
        logger.atLevel(level).log(line)
    }

    /** Logs where an error happened, never the exception message, which may contain content or tokens. */
    fun failure(name: String, exception: Throwable, vararg fields: Pair<String, Any?>) {
        val frames = exception.stackTrace.filter { it.className.startsWith("no.nav.transkriberit") }.take(8).map {
            mapOf("file" to it.fileName, "line" to it.lineNumber, "function" to it.methodName)
        }
        event(name, Level.WARN, "error_type" to exception.javaClass.simpleName, "frames" to frames, *fields)
    }

    fun <T> withRecording(id: String?, block: () -> T): T = scoped(recordingId, id, block)

    fun <T> withMeeting(id: String?, block: () -> T): T = scoped(meetingId, id, block)

    fun currentRecording(): String? = recordingId.get()

    fun currentMeeting(): String? = meetingId.get()

    private fun <T> scoped(holder: ThreadLocal<String?>, value: String?, block: () -> T): T {
        val previous = holder.get()
        holder.set(value)
        try {
            return block()
        } finally {
            holder.set(previous)
        }
    }
}
