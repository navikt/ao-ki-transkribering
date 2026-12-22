package no.nav.transkriberit.llm

import no.nav.transkriberit.config.Settings
import no.nav.transkriberit.prompts.PromptCatalog
import no.nav.transkriberit.web.ApiException
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.http.HttpStatus
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SummaryValidationTest {
    private val logic = SummaryLogic(PromptCatalog(), Settings.from(emptyMap<String, String>()::get))

    private fun schemaErrors(text: String) =
        assertFailsWith<SchemaException> { Schemas.compactReview.validate(text) }.types

    @Test
    fun `review validation reports Pydantic error types`() {
        assertEquals(setOf("json_invalid"), schemaErrors("{"))
        assertEquals(setOf("missing"), schemaErrors("""{"conflicts": [], "missing_topics": []}"""))
        assertEquals(setOf("bool_type"), schemaErrors("""{"conflicts": [], "missing_topics": [], "accepted": [1]}"""))
        assertEquals(setOf("extra_forbidden"), schemaErrors("""{"conflicts": [], "missing_topics": [], "accepted": [], "x": 1}"""))
        assertEquals(setOf("greater_than_equal"),
            schemaErrors("""{"conflicts": [{"id": 0, "source_ids": [0]}], "missing_topics": [], "accepted": []}"""))
        assertEquals(setOf("value_error"),
            schemaErrors("""{"conflicts": [{"id": "01", "source_ids": [1]}], "missing_topics": [], "accepted": []}"""))
        assertEquals(setOf("too_short"),
            schemaErrors("""{"conflicts": [{"id": 0, "source_ids": []}], "missing_topics": [], "accepted": []}"""))
    }

    @Test
    fun `identifiers accept canonical decimal strings`() {
        Schemas.compactReview.validate("""{"conflicts": [{"id": "3", "source_ids": ["12", 4]}], "missing_topics": [], "accepted": [true]}""")
    }

    private fun status(body: String) = assertFailsWith<ApiException> { logic.parse(body) }.status

    @ParameterizedTest
    @ValueSource(strings = [
        """{}""",
        """{"transkripsjon": 1}""",
        """{"transkripsjon": "x", "modell": "unknown"}""",
        """{"transkripsjon": "x", "overrides": {}}""",
        """{"transkripsjon": "x", "overrides": {"temperature": true}}""",
        """{"transkripsjon": "x", "overrides": {"top_p": 0}}""",
        """{"transkripsjon": "x", "overrides": {"max_tokens": 300.0}}""",
        """{"transkripsjon": "x", "overrides": {"unknown": 1}}""",
        """{"transkripsjon": "x", "overrides": {"system_prompt": "s"}}""",
        """{"transkripsjon": "x", "overrides": {"system_prompt": " ", "user_prompt": "{transkripsjon}"}}""",
        """{"transkripsjon": "x", "overrides": {"system_prompt": "s", "user_prompt": "no placeholder"}}""",
    ])
    fun `invalid requests are rejected with 422`(body: String) {
        assertEquals(HttpStatus.UNPROCESSABLE_CONTENT, status(body))
    }

    @Test
    fun `valid overrides are accepted and extra top-level fields ignored`() {
        val request = logic.parse("""{"transkripsjon": "x", "ekstra": 1, "overrides": {"temperature": 1, "max_tokens": 128}}""")
        assertEquals(SummaryOverrides(temperature = 1.0, maxTokens = 128), request.overrides)
    }

    @Test
    fun `overrides require a versioned scenario`() {
        val request = logic.parse("""{"transkripsjon": "x", "scenario": "egendefinert", "overrides": {"temperature": 1}}""")
        val error = assertFailsWith<ApiException> { logic.prompt(logic.action("referat"), request) }
        assertEquals(HttpStatus.BAD_REQUEST, error.status)
    }

    @Test
    fun `job errors map to safe messages`() {
        assertEquals("Genereringen feilet. Prøv igjen.", SummaryLogic.jobError(IllegalStateException("secret")))
        assertEquals("Kort", SummaryLogic.jobError(TranscriptProcessingException("Kort")))
    }

    @Test
    fun `job IDs are parsed like Python UUIDs`() {
        assertEquals("12345678-1234-1234-1234-1234567890ab", canonicalUuid("{urn:uuid:12345678123412341234-1234567890AB}"))
        assertEquals(null, canonicalUuid("not-a-uuid"))
    }
}
