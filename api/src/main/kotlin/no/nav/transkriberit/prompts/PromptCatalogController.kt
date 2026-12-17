package no.nav.transkriberit.prompts

import jakarta.servlet.http.HttpServletResponse
import no.nav.transkriberit.web.ApiException
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController

@RestController
class PromptCatalogController(private val catalog: PromptCatalog) {

    @GetMapping("/api/llm/handlinger")
    fun actions() = mapOf(
        "handlinger" to catalog.actions.values.map { mapOf("id" to it.id, "tittel" to it.tittel, "beskrivelse" to it.beskrivelse) },
    )

    @GetMapping("/api/llm/referat-scenarier")
    fun scenarios(): Map<String, Any> {
        val current = catalog.currentPrompts.map(PromptVersion::id).toSet()
        return mapOf(
            "scenarier" to catalog.scenarios.values.map { scenario ->
                buildMap {
                    put("id", scenario.id)
                    put("tittel", scenario.tittel)
                    put("beskrivelse", scenario.beskrivelse)
                    put("standard", scenario.id == PromptCatalog.STANDARD_SCENARIO)
                    put("current", scenario.id in current)
                    scenario.profile?.let { put("prompt", it.metadata()) }
                }
            },
        )
    }

    @GetMapping("/api/llm/prompt-definitions/{scenarioId}")
    fun promptDefinition(@PathVariable scenarioId: String, response: HttpServletResponse): Map<String, Any> {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store")
        val profile = catalog.scenario(scenarioId)?.profile
            ?: throw ApiException(HttpStatus.NOT_FOUND, "Denne malen har ikke et avansert redigeringsoppsett")
        return buildMap {
            put("prompt", profile.metadata())
            put("system_prompt", profile.systemPrompt)
            put("user_prompt", profile.userPrompt)
            put("temperature", profile.temperature)
            put("top_p", profile.topP)
            put("max_tokens", profile.maxTokens)
            put("context_tokens", profile.numCtx)
            profile.repeatPenalty?.let { put("repeat_penalty", it) }
        }
    }
}
