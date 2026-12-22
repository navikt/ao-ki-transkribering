package no.nav.transkriberit.transcription

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SegmentCollectorTest {

    private fun transcript(text: String, start: Double = 0.0, end: Double = 3.0) =
        Transcript(text, listOf(Segment(start, end, text, "SPEAKER_00")))

    private val section = 30 * SAMPLE_RATE

    @Test
    fun `drops words repeated in the shared second and moves the segment past it`() {
        val collector = SegmentCollector()
        collector.add(transcript("vi starter møtet nå"), AudioChunk(section, 0.0))

        val next = collector.add(transcript("Møtet nå. Første sak", 0.0, 4.0), AudioChunk(section, 29.0, overlapS = 1.0))

        assertEquals("Første sak", next?.tekst)
        assertEquals(Segment(30.0, 33.0, "Første sak", "SPEAKER_00"), next?.segmenter?.single())
    }

    @Test
    fun `keeps text when sections do not overlap or only one word matches`() {
        val collector = SegmentCollector()
        collector.add(transcript("vi starter møtet nå"), AudioChunk(section, 0.0))

        assertEquals("nå er vi i gang", collector.add(transcript("nå er vi i gang"), AudioChunk(section, 29.0, 1.0))?.tekst)
        assertEquals("i gang igjen", collector.add(transcript("i gang igjen"), AudioChunk(section, 59.0))?.tekst)
    }

    @Test
    fun `returns null for silence and forgets the previous words`() {
        val collector = SegmentCollector()
        collector.add(transcript("møtet nå"), AudioChunk(section, 0.0))

        assertNull(collector.add(transcript(" "), AudioChunk(section, 29.0, 1.0)))
        assertEquals("møtet nå", collector.add(transcript("møtet nå"), AudioChunk(section, 58.0, 1.0))?.tekst)
    }

    @Test
    fun `rounds half to even like Python`() {
        assertEquals(0.12, round(0.125, 2))
        assertEquals(2.67, round(2.675, 2))
    }
}
