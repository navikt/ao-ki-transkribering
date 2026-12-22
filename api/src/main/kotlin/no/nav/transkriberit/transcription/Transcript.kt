package no.nav.transkriberit.transcription

import java.math.BigDecimal
import java.math.RoundingMode

const val SAMPLE_RATE = 16_000

/** Overlap kept between forced cuts, as worker/transkribering/konstanter.py OVERLAPP_S. */
private const val OVERLAP_S = 1.0

data class Segment(val start: Double, val slutt: Double, val tekst: String, val taler: String?)

data class Transcript(val tekst: String, val segmenter: List<Segment>, val advarsler: List<String> = emptyList())

/** Python's round(): half-even on the exact binary value. */
fun round(value: Double, digits: Int): Double = BigDecimal(value).setScale(digits, RoundingMode.HALF_EVEN).toDouble()

/** Accepts the service's own `{tekst, segmenter}` shape and OpenAI's verbose_json. */
@Suppress("UNCHECKED_CAST")
fun normalizeTranscript(payload: Map<String, Any?>): Transcript {
    fun number(value: Any?) = (value as? Number)?.toDouble() ?: 0.0
    if ("tekst" in payload && "segmenter" in payload) {
        val segments = (payload["segmenter"] as List<Map<String, Any?>>).map {
            Segment(number(it["start"]), number(it["slutt"]), it["tekst"] as String, it["taler"] as String?)
        }
        return Transcript(payload["tekst"] as String, segments, (payload["advarsler"] as List<String>?).orEmpty())
    }
    val text = payload["text"]?.toString()?.trim().orEmpty()
    val raw = payload["segments"]
    val segments = when {
        raw is List<*> -> raw.filterIsInstance<Map<String, Any?>>().mapNotNull { segment ->
            val words = segment["text"]?.toString()?.trim().orEmpty()
            words.takeIf(String::isNotEmpty)?.let {
                val speaker = segment["speaker"]?.toString()?.takeIf(String::isNotEmpty) ?: "SPEAKER_00"
                Segment(number(segment["start"]), number(segment["end"]), it, speaker)
            }
        }
        text.isNotEmpty() -> listOf(Segment(0.0, 0.0, text, "SPEAKER_00"))
        else -> emptyList()
    }
    return Transcript(text, segments, (payload["warnings"] as List<String>?).orEmpty())
}

class AudioChunk(val samples: Int, val startS: Double, val overlapS: Double = 0.0)

/** Removes matching boundary words only when adjacent chunks share audio (SegmentSamler in Python). */
class SegmentCollector {
    private var lastWords = listOf<String>()
    private var lastEndS = 0.0

    fun add(result: Transcript?, chunk: AudioChunk): Transcript? {
        val previousEnd = lastEndS
        val durationS = chunk.samples.toDouble() / SAMPLE_RATE
        lastEndS = chunk.startS + durationS
        if (result == null || result.tekst.isBlank()) {
            lastWords = emptyList()
            return null
        }
        val segments = result.segmenter.ifEmpty { listOf(Segment(0.0, durationS, result.tekst, "SPEAKER_00")) }
        val words = words(segments.joinToString(" ") { it.tekst })
        var remove = 0
        if (chunk.overlapS != 0.0 && segments[0].start < chunk.overlapS &&
            Math.abs(previousEnd - chunk.startS - chunk.overlapS) < 0.02
        ) {
            val most = minOf(lastWords.size, words.size, (chunk.overlapS * 8).toInt())
            remove = (most downTo 2).firstOrNull { lastWords.takeLast(it) == words.take(it) } ?: 0
        }
        val kept = segments.mapNotNull { segment ->
            val spans = WORD.findAll(segment.tekst).toList()
            val cut = minOf(remove, spans.size)
            remove -= cut
            var text = segment.tekst
            var start = segment.start
            if (cut > 0) {
                text = text.substring(spans[cut - 1].range.last + 1).trimStart()
                start = maxOf(start, chunk.overlapS)
            }
            text.takeIf { it.isNotBlank() }?.let {
                segment.copy(start = round(chunk.startS + start, 2), slutt = round(chunk.startS + segment.slutt, 2), tekst = it)
            }
        }
        val text = kept.joinToString(" ") { it.tekst }.trim()
        if (text.isEmpty()) return null
        lastWords = (lastWords + words(text)).takeLast((OVERLAP_S * 8).toInt())
        return Transcript(text, kept)
    }

    private fun words(text: String) =
        text.split(WHITESPACE).filter(String::isNotEmpty).map { it.lowercase().replace("ß", "ss").trim { c -> c in PUNCTUATION } }

    private companion object {
        val WORD = Regex("\\S+")
        val WHITESPACE = Regex("\\s+")
        const val PUNCTUATION = ".,:;!?()\""
    }
}
