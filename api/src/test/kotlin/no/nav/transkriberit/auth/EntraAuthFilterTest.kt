package no.nav.transkriberit.auth

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FakeIntrospector : TokenIntrospector {
    var answer: () -> Claims = { mapOf("active" to false) }
    val tokens = mutableListOf<String>()
    override fun introspect(token: String): Claims {
        tokens += token
        return answer()
    }
}

@SpringBootTest(properties = ["AUTH_REQUIRED=true", "NAIS_TOKEN_INTROSPECTION_ENDPOINT=http://texas.invalid"])
@AutoConfigureMockMvc
class EntraAuthFilterTest(@Autowired private val mvc: MockMvc, @Autowired private val texas: FakeIntrospector) {

    @TestConfiguration
    class Fakes {
        @Bean
        @Primary
        fun fakeIntrospector() = FakeIntrospector()
    }

    @BeforeEach
    fun reset() {
        texas.answer = { mapOf("active" to false) }
        texas.tokens.clear()
    }

    @Test
    fun `probes are public`() {
        mvc.get("/isAlive").andExpect { status { isOk() } }
        mvc.get("/isReady").andExpect { status { isOk() } }
        assertEquals(emptyList(), texas.tokens)
    }

    @Test
    fun `a missing token is 401 with a bearer challenge`() {
        mvc.get("/api/config").andExpect {
            status { isUnauthorized() }
            header { string("WWW-Authenticate", "Bearer") }
            header { string("Cache-Control", "no-store") }
            content { json("""{"detail": "Innlogging kreves"}""", strict = true) }
        }
    }

    @Test
    fun `an inactive token is 401`() {
        mvc.get("/api/config") { header("Authorization", "Bearer abc") }.andExpect { status { isUnauthorized() } }
        assertEquals(listOf("abc"), texas.tokens)
    }

    @Test
    fun `an active token reaches the route`() {
        texas.answer = { mapOf("active" to true, "oid" to "object", "tid" to "tenant") }
        mvc.get("/api/config") { header("Authorization", "bearer  abc") }.andExpect { status { isOk() } }
    }

    @Test
    fun `token service failures are 503 without a challenge`() {
        texas.answer = { error("down") }
        mvc.get("/api/config") { header("Authorization", "Bearer abc") }.andExpect {
            status { isServiceUnavailable() }
            header { doesNotExist("WWW-Authenticate") }
            content { json("""{"detail": "Innlogging kunne ikke kontrolleres"}""", strict = true) }
        }
        texas.answer = { mapOf("active" to "yes") }
        mvc.get("/api/config") { header("Authorization", "Bearer abc") }.andExpect { status { isServiceUnavailable() } }
    }

    @Test
    fun `ambiguous authorization headers are rejected without introspection`() {
        mvc.get("/api/config") { header("Authorization", "Bearer a", "Bearer b") }.andExpect { status { isUnauthorized() } }
        mvc.get("/api/config") { header("Authorization", "Basic abc") }.andExpect { status { isUnauthorized() } }
        assertEquals(emptyList(), texas.tokens)
    }
}

class OwnerIdTest {
    @Test
    fun `matches the Python owner id`() {
        assertEquals(
            "3bb7c9054124f95e0a3fe069109ecd0cb105fe84dd0ff8cbaaded6e3d4326412",
            ownerId(mapOf("oid" to "object", "tid" to "tenant"), authRequired = true),
        )
        assertEquals(
            ownerId(mapOf("sub" to "object", "tid" to "tenant"), authRequired = true),
            ownerId(mapOf("oid" to "", "sub" to "object", "tid" to "tenant"), authRequired = true),
        )
    }

    @Test
    fun `local fallback only without authentication`() {
        assertEquals("local", ownerId(null, authRequired = false))
        assertNull(ownerId(null, authRequired = true))
        assertNull(ownerId(mapOf("oid" to 42), authRequired = true))
    }
}
