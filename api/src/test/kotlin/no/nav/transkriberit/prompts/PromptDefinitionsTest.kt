package no.nav.transkriberit.prompts

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PromptDefinitionsTest {

    private val valid = mapOf<String, Any?>(
        "id" to "x_0_1", "title" to "X", "version" to "0.1", "mode" to "ett_steg",
        "system_prompt" to "s", "user_prompt" to "u", "max_tokens" to 10L, "repeat_penalty" to 1.05,
    )

    @Test
    fun `the packaged catalogue loads every current profile`() {
        val catalog = PromptCatalog()

        assertEquals(listOf("basis_0_4", "utfyllende_0_4", "generell_0_4", "egendefinert"), catalog.scenarios.keys.toList())
        assertEquals(mapOf("id" to "generell_0_4", "title" to "Generell 0.4", "version" to "0.4", "mode" to "ett_steg", "based_on" to "utfyllende_0_4"),
            catalog.scenarios.getValue("generell_0_4").profile!!.metadata())
        assertEquals(3072, catalog.scenarios.getValue("generell_0_4").profile!!.maxTokens)
    }

    @Test
    fun `rejects malformed definitions like the Python loader`() {
        PromptDefinitions.validate("x_0_1", valid)
        val broken = listOf(
            valid + ("id" to "other"),
            valid + ("title" to " "),
            valid + ("max_tokens" to 0L),
            valid + ("max_tokens" to 1.5),
            valid + ("repeat_penalty" to 2.5),
            valid + ("repeat_penalty" to Double.NaN),
            valid - "user_prompt",
            valid + ("texts" to mapOf("A" to 1L)),
        )
        broken.forEach { assertFailsWith<IllegalArgumentException>(it.toString()) { PromptDefinitions.validate("x_0_1", it) } }
        assertFailsWith<IllegalArgumentException> { PromptDefinitions.load("../secret") }
    }
}
