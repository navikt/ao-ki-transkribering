package no.nav.transkriberit.metrics

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class MetricsTest {

    @Test
    fun `exposes the retry counter before the first retry`() {
        val registry = SimpleMeterRegistry()
        val metrics = Metrics(registry)
        assertEquals(0.0, registry.get("transkriberit.speech.retries").counter().count())

        metrics.speechRetry()
        assertEquals(1.0, registry.get("transkriberit.speech.retries").counter().count())
    }
}
