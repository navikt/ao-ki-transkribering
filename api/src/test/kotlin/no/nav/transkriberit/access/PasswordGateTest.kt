package no.nav.transkriberit.access

import no.nav.transkriberit.auth.CLAIMS_ATTRIBUTE
import no.nav.transkriberit.config.Settings
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import tools.jackson.databind.json.JsonMapper
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val PASSWORD = "synthetic-demo-password"
private const val KEY = "synthetic-signing-key-with-at-least-32-bytes"
private val LOCAL = MessageDigest.getInstance("SHA-256").digest("local".toByteArray()).joinToString("") { "%02x".format(it) }

private class MutableClock(var seconds: Double = 1_800_000_000.0) : Clock() {
    override fun getZone() = ZoneOffset.UTC
    override fun withZone(zone: java.time.ZoneId?) = this
    override fun instant(): Instant = Instant.ofEpochMilli((seconds * 1000).toLong())
}

class PasswordGateTest {
    private val clock = MutableClock()
    private var nanos = 0L

    private fun env(vararg values: Pair<String, String>): (String) -> String? = mapOf(*values)::get

    private fun gate(
        auth: Boolean = false, password: String = PASSWORD, key: String = KEY, origins: String? = null,
    ): PasswordGate {
        val settings = Settings.from(env(*listOfNotNull(
            if (auth) "NAIS_CLUSTER_NAME" to "test-gcp" else null,
            origins?.let { "FEEDBACK_ALLOWED_ORIGINS" to it },
        ).toTypedArray()))
        val config = PasswordGateConfig.from(env("ACCESS_PASSWORD" to password, "ACCESS_SESSION_KEY" to key), settings.authRequired)
        return PasswordGate(config, settings, JsonMapper.builder().build(), clock, LoginLimiter({ nanos }))
    }

    private class Result(val response: MockHttpServletResponse, val passed: Boolean, val request: MockHttpServletRequest)

    private fun call(
        gate: PasswordGate, method: String, path: String, body: String? = null,
        contentType: String? = "application/x-www-form-urlencoded", scheme: String = "http",
        headers: Map<String, String> = emptyMap(), claims: Map<String, Any?>? = null,
    ): Result {
        val request = MockHttpServletRequest(method, path).apply {
            this.scheme = scheme
            serverName = "testserver"
            addHeader("Host", "testserver")
            if (body != null) {
                setContent(body.toByteArray())
                contentType?.let { this.contentType = it }
            }
            headers.forEach { (name, value) -> addHeader(name, value) }
            claims?.let { setAttribute(CLAIMS_ATTRIBUTE, it) }
        }
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()
        gate.filter(request, response, chain)
        return Result(response, chain.request != null, request)
    }

    private fun login(gate: PasswordGate, password: String = PASSWORD, vararg headers: Pair<String, String>, claims: Map<String, Any?>? = null, scheme: String = "http") =
        call(gate, "POST", "/login", "password=$password", headers = mapOf(*headers), claims = claims, scheme = scheme)

    private fun cookieOf(result: Result) = result.response.getHeader("Set-Cookie")!!.substringBefore(';')

    @Test
    fun `disabled gate passes everything`() {
        val gate = PasswordGate(PasswordGateConfig.from(env(), false), Settings.from(env()), JsonMapper.builder().build())
        assertTrue(call(gate, "GET", "/api/config").passed)
        assertTrue(call(gate, "GET", "/login").passed)
    }

    @ParameterizedTest
    @CsvSource(
        "true,,", "true,'',", "false,,long", "false,password,", "true,password,short", "false,'',''", "false,,''",
        nullValues = ["NULL"],
    )
    fun `an enabled gate fails closed`(flag: String, password: String?, key: String?) {
        val values = listOfNotNull("ACCESS_PASSWORD_REQUIRED" to flag, password?.let { "ACCESS_PASSWORD" to it }, key?.let { "ACCESS_SESSION_KEY" to it })
        assertThrows<IllegalStateException> { PasswordGateConfig.from(env(*values.toTypedArray()), false) }
    }

    @Test
    fun `the key length is counted in UTF-8 bytes`() {
        assertTrue(PasswordGateConfig.from(env("ACCESS_PASSWORD" to PASSWORD, "ACCESS_SESSION_KEY" to "ø".repeat(16)), false).enabled)
        assertThrows<IllegalStateException> {
            PasswordGateConfig.from(env("ACCESS_PASSWORD" to PASSWORD, "ACCESS_SESSION_KEY" to "ø".repeat(15)), false)
        }
        assertThrows<IllegalStateException> {
            PasswordGateConfig.from(env("ACCESS_PASSWORD" to "æ".repeat(400), "ACCESS_SESSION_KEY" to KEY), false)
        }
    }

    @Test
    fun `every path except exact probes and login is blocked`() {
        val gate = gate()
        for (path in listOf("/api/config", "/static/app.js", "/docs", "/isAlive/extra", "/isAlive/", "/login/extra", "/login/")) {
            val result = call(gate, "GET", path)
            assertFalse(result.passed)
            assertEquals(401, result.response.status)
            assertEquals("""{"detail":"Skriv inn passordet for å åpne demoen.","reason":"access_password"}""", result.response.contentAsString)
            assertEquals("true", result.response.getHeader("X-Access-Password-Required"))
            assertEquals("no-store", result.response.getHeader("Cache-Control"))
        }
        for (path in listOf("/isAlive", "/isReady")) {
            assertTrue(call(gate, "GET", path).passed)
            assertTrue(call(gate, "HEAD", path).passed)
            assertEquals(401, call(gate, "POST", path).response.status)
        }
        assertEquals(200, call(gate, "GET", "/login").response.status)
        assertEquals("", call(gate, "HEAD", "/login").response.contentAsString)
        assertEquals(401, call(gate, "PUT", "/login").response.status)
        assertEquals(401, call(gate, "DELETE", "/login").response.status)
    }

    @Test
    fun `only page navigation redirects`() {
        val gate = gate()
        val html = mapOf("Accept" to "text/html")
        val page = call(gate, "GET", "/", headers = html)
        assertEquals(303, page.response.status)
        assertEquals("/login", page.response.getHeader("Location"))
        assertEquals(303, call(gate, "GET", "/docs", headers = html).response.status)
        assertEquals(401, call(gate, "POST", "/", headers = html).response.status)
        assertEquals(401, call(gate, "GET", "/api/config", headers = html).response.status)
        assertEquals(401, call(gate, "GET", "/", headers = html + ("Sec-Fetch-Dest" to "empty")).response.status)
    }

    @Test
    fun `required authentication never falls back to the local owner`() {
        val gate = gate(auth = true, origins = "https://demo.invalid")
        assertEquals(401, call(gate, "GET", "/login").response.status)
        assertEquals(401, login(gate).response.status)
        val employee = mapOf("active" to true, "tid" to "tenant", "oid" to "one")
        assertEquals(200, call(gate, "GET", "/login", claims = employee).response.status)
        val ok = login(gate, claims = employee, scheme = "https")
        assertEquals(303, ok.response.status)
        val cookie = mapOf("Cookie" to cookieOf(ok))
        assertTrue(call(gate, "GET", "/api/config", headers = cookie, claims = employee).passed)
        assertFalse(call(gate, "GET", "/api/config", headers = cookie, claims = employee + ("oid" to "two")).passed)
    }

    @Test
    fun `login is accessible and does not echo secrets`() {
        val gate = gate()
        val page = call(gate, "GET", "/login").response
        assertTrue("lang=\"nb\"" in page.contentAsString && "syntetiske data" in page.contentAsString)
        assertTrue("<label for=\"password\">Passord</label>" in page.contentAsString)
        assertEquals("no-store", page.getHeader("Cache-Control"))
        assertEquals("same-origin", page.getHeader("Referrer-Policy"))
        val failed = login(gate, "wrong-guess").response
        assertEquals(401, failed.status)
        assertTrue("role=\"alert\"" in failed.contentAsString && "wrong-guess" !in failed.contentAsString)
        val success = login(gate)
        assertEquals(303, success.response.status)
        assertEquals("/", success.response.getHeader("Location"))
        assertTrue(PASSWORD !in success.response.contentAsString + success.response.getHeader("Set-Cookie"))
        val after = call(gate, "GET", "/api/config", headers = mapOf("Cookie" to cookieOf(success)))
        assertTrue(after.passed)
        assertNotNull(after.request.getAttribute(ACCESS_EXPIRY_ATTRIBUTE))
    }

    @ParameterizedTest
    @CsvSource("false,http,ao_gate,false", "false,https,__Host-ao_gate,true", "true,https,__Host-ao_gate,true", "true,http,__Host-ao_gate,true")
    fun `cookie flags`(auth: Boolean, scheme: String, name: String, secure: Boolean) {
        val gate = gate(auth = auth, origins = "https://demo.invalid")
        val claims = if (auth) mapOf("active" to true, "oid" to "one") else null
        val cookie = login(gate, claims = claims, scheme = scheme).response.getHeader("Set-Cookie")!!
        assertTrue(cookie.startsWith("$name="))
        assertEquals(secure, "; Secure" in cookie)
        for (part in listOf("; HttpOnly", "; Path=/", "; SameSite=lax", "; Max-Age=$SESSION_SECONDS")) assertTrue(part in cookie)
        assertFalse("Domain=" in cookie)
    }

    @Test
    fun `cross-site logins are denied`() {
        val claims = mapOf("active" to true, "oid" to "one")
        for (headers in listOf(
            arrayOf("Origin" to "https://evil.invalid"), arrayOf("Origin" to "null"), arrayOf("Sec-Fetch-Site" to "cross-site"),
            arrayOf("Origin" to "https://demo.invalid", "Sec-Fetch-Site" to "cross-site"),
        )) {
            val result = login(gate(auth = true, origins = "https://demo.invalid"), PASSWORD, *headers, claims = claims)
            assertEquals(403, result.response.status)
            assertNull(result.response.getHeader("Set-Cookie"))
        }
        val gate = gate(auth = true, origins = "https://demo.invalid")
        assertEquals(303, login(gate, PASSWORD, claims = claims).response.status)
        assertEquals(303, login(gate, PASSWORD, "Origin" to "https://demo.invalid", "Sec-Fetch-Site" to "same-origin", claims = claims).response.status)
        // A deployed app never trusts the raw host.
        val deployed = gate(auth = true)
        assertEquals(403, call(deployed, "POST", "/login", "password=$PASSWORD", headers = mapOf("Origin" to "http://testserver"), claims = claims).response.status)
    }

    @Test
    fun `the form is bounded and validated without echo`() {
        val gate = gate()
        for ((body, type, status) in listOf(
            Triple("""{"password":"do-not-echo"}""", "application/json", 415),
            Triple("password=do-not-echo&password=again", "application/x-www-form-urlencoded", 400),
            Triple("password=do-not-echo&extra=field", "application/x-www-form-urlencoded", 400),
            Triple("other=do-not-echo", "application/x-www-form-urlencoded", 400),
            Triple("password=" + "x".repeat(513), "application/x-www-form-urlencoded", 400),
            Triple("password=" + "x".repeat(2048), "application/x-www-form-urlencoded", 413),
            Triple("password=%FF", "application/x-www-form-urlencoded", 400),
            Triple("", "application/x-www-form-urlencoded", 400),
        )) {
            val response = call(gate, "POST", "/login", body, type).response
            assertEquals(status, response.status, body.take(40))
            assertFalse("do-not-echo" in response.contentAsString)
            nanos += 60_000_000_000L
        }
        val raw = MockHttpServletRequest("POST", "/login").apply {
            contentType = "application/x-www-form-urlencoded"
            setContent(byteArrayOf('p'.code.toByte(), '='.code.toByte(), 0xff.toByte()))
        }
        val response = MockHttpServletResponse()
        gate.filter(raw, response, MockFilterChain())
        assertEquals(400, response.status)
        // Percent escapes and plus signs decode like Python's unquote_plus.
        val encoded = gate(password = "a b+c%æ")
        assertEquals(303, call(encoded, "POST", "/login", "password=a+b%2Bc%25%C3%A6").response.status)
    }

    @Test
    fun `the principal limit returns Retry-After and recovers`() {
        val gate = gate()
        repeat(LoginLimiter.PRINCIPAL_LIMIT) { assertEquals(401, login(gate, "wrong").response.status) }
        val limited = login(gate).response
        assertEquals(429, limited.status)
        assertTrue(limited.getHeader("Retry-After")!!.toInt() in 1..61)
        nanos += LoginLimiter.WINDOW_SECONDS * 1_000_000_000L
        assertEquals(303, login(gate).response.status)
    }

    @Test
    fun `global attempts and principal storage are bounded`() {
        val limiter = LoginLimiter({ 0L })
        repeat(LoginLimiter.GLOBAL_LIMIT) { assertEquals(0, limiter.consume("owner-$it")) }
        assertTrue(limiter.consume("another") > 0)
        val small = LoginLimiter({ 0L }, maxPrincipals = 2)
        assertEquals(0, small.consume("one"))
        assertEquals(0, small.consume("two"))
        assertTrue(small.consume("three") > 0)
        assertEquals(2, small.size)
    }

    @Test
    fun `tampered, duplicate and oversized cookies are rejected`() {
        val gate = gate()
        val token = cookieOf(login(gate)).substringAfter('=')
        val tampered = token.dropLast(1) + (if (token.last() != '0') "0" else "1")
        for (cookie in listOf("ao_gate=$tampered", "ao_gate=$token; ao_gate=$token", "ao_gate=" + "x".repeat(9000), "ao_gate=" + "1.".repeat(200))) {
            assertEquals(401, call(gate, "GET", "/api/config", headers = mapOf("Cookie" to cookie)).response.status)
        }
        assertTrue(call(gate, "GET", "/api/config", headers = mapOf("Cookie" to "other=1; ao_gate=$token")).passed)
    }

    @Test
    fun `sessions last exactly eight hours`() {
        val gate = gate()
        val cookie = mapOf("Cookie" to cookieOf(login(gate)))
        clock.seconds += SESSION_SECONDS - 1
        assertTrue(call(gate, "GET", "/api/config", headers = cookie).passed)
        clock.seconds += 1
        assertFalse(call(gate, "GET", "/api/config", headers = cookie).passed)
    }

    @Test
    fun `future or overlong signed tokens are rejected`() {
        val gate = gate()
        val now = clock.seconds.toLong()
        for ((issued, expiry) in listOf(now + 1 to now + 1 + SESSION_SECONDS, now to now + SESSION_SECONDS + 1, now to now, now - SESSION_SECONDS to now)) {
            val payload = "1.$issued.$expiry.$LOCAL.${gate.fingerprint}"
            assertNull(gate.verify("$payload.${gate.sign(payload)}", LOCAL))
        }
        val payload = "1.$now.${now + SESSION_SECONDS}.$LOCAL.${gate.fingerprint}"
        assertEquals(now + SESSION_SECONDS, gate.verify("$payload.${gate.sign(payload)}", LOCAL))
    }

    @Test
    fun `rotating the password or the key ends sessions`() {
        val cookie = mapOf("Cookie" to cookieOf(login(gate())))
        assertTrue(call(gate(), "GET", "/api/config", headers = cookie).passed)
        assertFalse(call(gate(password = "rotated-password"), "GET", "/api/config", headers = cookie).passed)
        assertFalse(call(gate(key = KEY + "-rotated"), "GET", "/api/config", headers = cookie).passed)
    }

    @Test
    fun `tokens match the Python format`() {
        // Same HMAC construction as frontend/password_gate.py, so sessions survive the switch to Kotlin.
        val gate = gate()
        val token = cookieOf(login(gate)).substringAfter('=')
        // Computed with hmac/hashlib from Python for the same password and key.
        val fingerprint = "dcfa0be9627e0632157e024c23395df334ab09ad769b40f2d082950d01b1b579"
        val signature = "12e6f04cd09b1661b4e07a7b37fc1423d6df3b527d796de11d1af79f9d1ef4f4"
        assertEquals("1.1800000000.1800028800.$LOCAL.$fingerprint.$signature", token)
    }
}
