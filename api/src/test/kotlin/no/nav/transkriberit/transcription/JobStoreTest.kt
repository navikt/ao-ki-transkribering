package no.nav.transkriberit.transcription

import no.nav.transkriberit.config.Settings
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class JobStoreTest {

    @Test
    fun `reads jobs only by their canonical id`() {
        val store = JobStore(Settings.from(emptyMap<String, String>()::get))
        val id = store.create()

        assertEquals("venter", store.read(id)?.get("status"))
        assertNull(store.read(id.uppercase()))
        assertNull(store.read("../$id"))
    }

    @Test
    fun `cleanup removes finished jobs past retention and keeps running ones`() {
        val store = JobStore(Settings.from(mapOf("JOB_RETENTION_SECONDS" to "1")::get))
        val done = store.create().also { store.done(it, Transcript("Hei", emptyList())) }
        val failed = store.create().also { store.failed(it, "Feil", null) }
        val running = store.create().also { store.transcribing(it, "modell") }

        Thread.sleep(1100)

        assertEquals(2, store.cleanup())
        assertNull(store.read(done))
        assertNull(store.read(failed))
        assertEquals("transkriberer", store.read(running)?.get("status"))
    }
}
