package no.nav.transkriberit.modelapi

import no.nav.transkriberit.config.Settings
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ModelApiAuthTest {

    private fun auth(vararg env: Pair<String, String>) =
        ModelApiAuth(Settings.from(mapOf("MODEL_API_IAM_AUTH" to "true", *env)::get)) { audience -> "token-for-$audience" }

    @Test
    fun `adds a serverless identity token for the configured audience`() {
        val headers = auth("AI_PROXY_URL" to "https://models.example/").headers("https://models.example/v1/models")

        assertEquals(mapOf("X-Serverless-Authorization" to "Bearer token-for-https://models.example"), headers)
    }

    @Test
    fun `refuses plain HTTP, another host or an audience with a path`() {
        assertFailsWith<IllegalArgumentException> { auth("AI_PROXY_URL" to "http://models.example").headers("http://models.example/v1/models") }
        assertFailsWith<IllegalArgumentException> { auth("AI_PROXY_URL" to "https://models.example").headers("https://other.example/v1/models") }
        assertFailsWith<IllegalArgumentException> {
            auth("AI_PROXY_URL" to "https://models.example", "MODEL_API_AUDIENCE" to "https://models.example/v1").headers("https://models.example/v1/models")
        }
    }

    @Test
    fun `sends nothing when IAM auth is off`() {
        assertEquals(emptyMap(), ModelApiAuth(Settings.from(emptyMap<String, String>()::get)).headers("http://localhost:9000/v1/models"))
    }
}
