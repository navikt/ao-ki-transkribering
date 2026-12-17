package no.nav.transkriberit.config

import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

data class ModelChoice(val id: String, val label: String)

data class ModelChoices(val models: List<ModelChoice>, val default: String?, val locked: Boolean)

data class ClientConfig(val transcription: ModelChoices, val summary: ModelChoices)

@RestController
class ConfigController(private val settings: Settings) {
    @GetMapping("/api/config")
    fun config() = ClientConfig(
        transcription = choices(ModelSelection.transcriptionModels(settings.transcriptionModel)),
        summary = choices(ModelSelection.summaryModels(settings.llmBackend, settings.llmModel)),
    )

    private fun choices(models: List<String>) = ModelChoices(
        models = models.map { ModelChoice(it, LABELS[it] ?: it) },
        default = models.firstOrNull(),
        locked = models.size < 2,
    )

    private companion object {
        val LABELS = mapOf(
            "nordlyd-qwen06b-preview" to "Nordlyd Qwen 0.6B (preview)",
            "nb-whisper-large" to "NB-Whisper Large",
            "nb-whisper-small" to "NB-Whisper Small",
            "borealis-12b" to "Borealis 12B",
            "borealis-4b" to "Borealis 4B",
        )
    }
}
