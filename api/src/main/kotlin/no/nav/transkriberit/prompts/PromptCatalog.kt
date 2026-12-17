package no.nav.transkriberit.prompts

import org.springframework.stereotype.Component

data class Action(val id: String, val tittel: String, val beskrivelse: String, val systemPrompt: String, val userPromptTemplate: String)

data class SummaryScenario(
    val id: String,
    val tittel: String,
    val beskrivelse: String,
    val systemPrompt: String,
    val userPromptTemplate: String,
    val profile: PromptVersion? = null,
)

/** The fixed LLM actions and summary scenarios, as in worker/prompts/handlinger.py. */
@Component
class PromptCatalog {
    val currentPrompts: List<PromptVersion> = listOf("basis_0_4", "utfyllende_0_4", "generell_0_4").map(PromptVersion::load)
    private val basis = currentPrompts.first()

    val scenarios: Map<String, SummaryScenario> = buildMap {
        currentPrompts.forEach { put(it.id, SummaryScenario(it.id, it.title, describe(it.id), it.systemPrompt, it.userPrompt, it)) }
        put(
            CUSTOM,
            SummaryScenario(
                id = CUSTOM,
                tittel = "Egendefinert",
                beskrivelse = "Egne instruksjoner for struktur og vektlegging av referatet.",
                systemPrompt = texts("meeting_fragments_0_1").getValue("EGENDEFINERT_SYSTEM"),
                userPromptTemplate = "{transkripsjon}",
            ),
        )
    }

    val actions: Map<String, Action> = listOf(
        action("sammendrag", "Løpende sammendrag", "Kort oversikt over hva som er snakket om hittil.", "sammendrag_0_1"),
        Action("referat", "Møtereferat", "Fullt samtalereferat basert på transkripsjonen.", basis.systemPrompt, basis.userPrompt),
        action("rullerende_referat", "Rullerende referatutkast", "Foreløpig referatutkast for pågående møte.", "rullerende_referat_0_1"),
        action("avtaler", "Avtaler og neste steg", "Trekker ut konkrete avtaler, frister og ansvar.", "avtaler_0_1"),
        action("kvalitetssjekk", "Kvalitetssjekk", "Finner tekst som bør vurderes ekstra før lagring.", "kvalitetssjekk_0_1"),
    ).associateBy(Action::id)

    fun scenario(id: String?): SummaryScenario? = scenarios[id ?: STANDARD_SCENARIO]

    private fun action(id: String, tittel: String, beskrivelse: String, definition: String): Action {
        val data = PromptDefinitions.load(definition)
        return Action(id, tittel, beskrivelse, data["system_prompt"] as String, data["user_prompt"] as String)
    }

    @Suppress("UNCHECKED_CAST")
    private fun texts(definition: String) = PromptDefinitions.load(definition)["texts"] as Map<String, String>

    private fun describe(id: String) = when {
        id.startsWith("basis_") -> "Kort prosa med kulepunkter for avtaler."
        id.startsWith("utfyllende_") -> "Utfyllende prosa med kulepunkter for avtaler."
        id.startsWith("generell_") -> "Nøytralt, utfyllende sammendrag i prosa uten Nav-kontekst."
        else -> error("Prompt profile has no scenario description: $id")
    }

    companion object {
        const val STANDARD_SCENARIO = "basis_0_4"
        const val CUSTOM = "egendefinert"
    }
}
