package no.nav.transkriberit.health

import no.nav.transkriberit.config.Settings
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

@RestController
class HealthController(private val settings: Settings) {
    @GetMapping("/isAlive")
    fun isAlive() = mapOf("status" to "ok")

    @GetMapping("/isReady")
    fun isReady() = mapOf(
        "status" to "ok",
        "transkripsjon_backend" to "remote",
        "transkripsjon_service_url" to settings.transcriptionServiceUrl,
    )
}
