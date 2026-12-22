package no.nav.transkriberit.access

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import no.nav.transkriberit.auth.claims
import no.nav.transkriberit.auth.ownerId
import no.nav.transkriberit.config.Settings
import no.nav.transkriberit.web.errorBody
import no.nav.transkriberit.web.originAllowed
import org.slf4j.LoggerFactory
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.core.env.Environment
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.time.Clock
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

const val SESSION_SECONDS = 8 * 60 * 60L
const val ACCESS_EXPIRY_ATTRIBUTE = "transkriberit.accessPasswordExpiresAt"
private const val MAX_BODY_BYTES = 2048
private const val MAX_PASSWORD_LENGTH = 512
private val TOKEN = Regex("1\\.(\\d{1,12})\\.(\\d{1,12})\\.([0-9a-f]{64})\\.([0-9a-f]{64})\\.([0-9a-f]{64})")
private val NAVIGATION_PATHS = setOf("/", "/docs", "/redoc", "/docs/oauth2-redirect")

private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
private fun same(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

/** Python's `urllib.parse.quote_plus`, to bound the configured password the way the login form is bounded. */
private fun quotePlus(text: String): String = buildString {
    for (byte in text.toByteArray(Charsets.UTF_8)) {
        val c = (byte.toInt() and 0xff).toChar()
        when {
            c == ' ' -> append('+')
            c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "_.-~" -> append(c)
            else -> append("%%%02X".format(byte.toInt() and 0xff))
        }
    }
}

/** Python's `unquote_plus` with strict UTF-8: invalid escapes stay literal, invalid UTF-8 fails. */
private fun unquotePlus(text: String): String {
    val bytes = ByteArrayOutputStream()
    val source = text.replace('+', ' ').toByteArray(Charsets.UTF_8)
    var i = 0
    while (i < source.size) {
        val hex = if (source[i] == '%'.code.toByte() && i + 2 < source.size) {
            val digits = String(source, i + 1, 2, Charsets.ISO_8859_1)
            if (digits.all { Character.digit(it, 16) >= 0 }) digits.toInt(16) else null
        } else null
        if (hex != null) {
            bytes.write(hex)
            i += 3
        } else {
            bytes.write(source[i].toInt())
            i += 1
        }
    }
    return Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
}

/** Settings for the shared demo password (`PasswordGateConfig`); an enabled gate fails closed when incomplete. */
class PasswordGateConfig(val enabled: Boolean, val authRequired: Boolean, val passwordDigest: ByteArray, val signingKey: ByteArray) {
    override fun toString() = "PasswordGateConfig(enabled=$enabled, authRequired=$authRequired)"

    companion object {
        fun from(env: (String) -> String?, authRequired: Boolean): PasswordGateConfig {
            val password = env("ACCESS_PASSWORD")
            val key = env("ACCESS_SESSION_KEY")
            val enabled = env("ACCESS_PASSWORD_REQUIRED").equals("true", ignoreCase = true) || password != null || key != null
            if (enabled) {
                check(!password.isNullOrEmpty()) { "ACCESS_PASSWORD is required when the password gate is enabled" }
                check(key != null && key.toByteArray(Charsets.UTF_8).size >= 32) {
                    "ACCESS_SESSION_KEY must contain at least 32 UTF-8 bytes"
                }
                check(password.codePointCount(0, password.length) <= MAX_PASSWORD_LENGTH &&
                    "password=${quotePlus(password)}".length <= MAX_BODY_BYTES) {
                    "ACCESS_PASSWORD exceeds the login input limit"
                }
            }
            return PasswordGateConfig(enabled, authRequired, sha256((password ?: "").toByteArray(Charsets.UTF_8)),
                (key ?: "").toByteArray(Charsets.UTF_8))
        }
    }
}

/** Bounds both attempts and principal storage in a single-replica process (`LoginLimiter`). */
class LoginLimiter(private val nanoTime: () -> Long = System::nanoTime, val maxPrincipals: Int = MAX_PRINCIPALS) {
    private var windowStart = nanoTime()
    private var total = 0
    private val principals = HashMap<String, Int>()

    val size: Int get() = synchronized(this) { principals.size }

    /** Zero when the attempt is allowed, otherwise the seconds to wait. */
    @Synchronized
    fun consume(owner: String): Long {
        val now = nanoTime()
        var elapsed = (now - windowStart) / 1e9
        if (elapsed >= WINDOW_SECONDS) {
            windowStart = now
            elapsed = 0.0
            total = 0
            principals.clear()
        }
        val retry = maxOf(1L, (WINDOW_SECONDS - elapsed).toLong() + 1)
        val count = principals[owner] ?: 0
        if (total >= GLOBAL_LIMIT || count >= PRINCIPAL_LIMIT || (owner !in principals && principals.size >= maxPrincipals)) {
            return retry
        }
        total += 1
        principals[owner] = count + 1
        return 0
    }

    companion object {
        const val WINDOW_SECONDS = 60
        const val PRINCIPAL_LIMIT = 5
        const val GLOBAL_LIMIT = 100
        const val MAX_PRINCIPALS = 256
    }
}

/**
 * Shared synthetic-demo access, checked after employee authentication (frontend/password_gate.py). A signed,
 * owner-bound cookie lasts exactly eight hours; rotating the password or the key ends every session.
 */
class PasswordGate(
    private val config: PasswordGateConfig,
    private val settings: Settings,
    private val json: JsonMapper,
    private val clock: Clock = Clock.systemUTC(),
    val limiter: LoginLimiter = LoginLimiter(),
) {
    private val log = LoggerFactory.getLogger(PasswordGate::class.java)
    val fingerprint = hmac("password-rotation:".toByteArray() + config.passwordDigest).hex()

    // HMAC pads keys with zeros, so one zero byte equals Python's empty key; Java rejects an empty key.
    private fun hmac(message: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(config.signingKey.takeIf { it.isNotEmpty() } ?: ByteArray(1), "HmacSHA256")) }
            .doFinal(message)

    private fun now() = clock.millis() / 1000.0

    fun sign(payload: String) = hmac("session:$payload".toByteArray(Charsets.US_ASCII)).hex()

    private fun cookieName(request: HttpServletRequest): Pair<String, Boolean> {
        val secure = config.authRequired || request.scheme in setOf("https", "wss")
        return (if (secure) "__Host-ao_gate" else "ao_gate") to secure
    }

    fun issue(owner: String): String {
        val issued = now().toLong()
        val payload = "1.$issued.${issued + SESSION_SECONDS}.$owner.$fingerprint"
        return "$payload.${sign(payload)}"
    }

    /** The session's expiry in epoch seconds, or null when the token is not valid for [owner]. */
    fun verify(token: String?, owner: String?): Long? {
        if (owner.isNullOrEmpty() || token == null || token.length > 320) return null
        val match = TOKEN.matchEntire(token) ?: return null
        val issued = match.groupValues[1].toLong()
        val expiry = match.groupValues[2].toLong()
        val now = now()
        if (issued > now || expiry <= now || expiry - issued != SESSION_SECONDS) return null
        val payload = token.substringBeforeLast('.')
        val signature = token.substringAfterLast('.')
        if (!(same(signature, sign(payload)) and same(match.groupValues[3], owner) and same(match.groupValues[4], fingerprint))) {
            return null
        }
        return expiry
    }

    private fun session(request: HttpServletRequest, owner: String?): Long? {
        val name = cookieName(request).first
        // Do not hand unbounded or duplicate cookie input to a general parser.
        val headers = request.getHeaders(HttpHeaders.COOKIE).toList()
        if (headers.sumOf { it.length } > 8192) return null
        val tokens = mutableListOf<String>()
        for (header in headers) {
            for (item in header.split(';')) {
                val trimmed = item.trim()
                val separator = trimmed.indexOf('=')
                if (separator >= 0 && trimmed.substring(0, separator) == name) {
                    tokens += trimmed.substring(separator + 1)
                    if (tokens.size > 1) return null
                }
            }
        }
        return if (tokens.size == 1) verify(tokens[0], owner) else null
    }

    private fun sameSiteRequest(request: HttpServletRequest): Boolean =
        !request.getHeader("Sec-Fetch-Site").orEmpty().equals("cross-site", ignoreCase = true) && originAllowed(request, settings)

    fun filter(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        if (!config.enabled || (request.method in setOf("GET", "HEAD") && request.requestURI in setOf("/isAlive", "/isReady"))) {
            chain.doFilter(request, response)
            return
        }
        val owner = ownerId(request.claims, config.authRequired, sha256("local".toByteArray()).hex())
        val path = request.requestURI
        if (owner != null && path == "/login" && request.method in setOf("GET", "HEAD", "POST")) {
            login(request, response, owner)
            return
        }
        val expiry = session(request, owner)
        if (expiry != null) {
            request.setAttribute(ACCESS_EXPIRY_ATTRIBUTE, expiry)
            chain.doFilter(request, response)
            return
        }
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store")
        response.setHeader("X-Access-Password-Required", "true")
        val accept = request.getHeader(HttpHeaders.ACCEPT).orEmpty()
        if (owner != null && path in NAVIGATION_PATHS && request.method in setOf("GET", "HEAD") && "text/html" in accept &&
            (request.getHeader("Sec-Fetch-Dest") ?: "document") == "document" &&
            (request.getHeader("Sec-Fetch-Mode") ?: "navigate") == "navigate"
        ) {
            response.status = 303
            response.setHeader(HttpHeaders.LOCATION, "/login")
            return
        }
        response.status = 401
        response.contentType = MediaType.APPLICATION_JSON_VALUE
        response.characterEncoding = "UTF-8"
        json.writeValue(response.writer, errorBody("Skriv inn passordet for å åpne demoen.") + ("reason" to "access_password"))
    }

    private fun login(request: HttpServletRequest, response: HttpServletResponse, owner: String) {
        if (request.method != "POST") return page(request, response)
        val retry = limiter.consume(owner)
        if (retry > 0) {
            response.setHeader(HttpHeaders.RETRY_AFTER, retry.toString())
            return page(request, response, "For mange forsøk. Vent litt og prøv igjen.", 429)
        }
        if (!sameSiteRequest(request)) return page(request, response, "Ugyldig avsender. Åpne innloggingssiden på nytt.", 403)
        val types = request.getHeaders(HttpHeaders.CONTENT_TYPE).toList()
        if (types.size != 1 || !types[0].substringBefore(';').trim().equals("application/x-www-form-urlencoded", ignoreCase = true)) {
            return page(request, response, "Send passordet med innloggingsskjemaet.", 415)
        }
        val raw = try {
            request.inputStream.readNBytes(MAX_BODY_BYTES + 1)
        } catch (_: java.io.IOException) {
            return page(request, response, "Innsendingen ble avbrutt. Prøv igjen.", 400)
        }
        if (raw.size > MAX_BODY_BYTES) return page(request, response, "Skjemaet er for stort.", 413)
        val password = try {
            form(raw)
        } catch (_: CharacterCodingException) {
            null
        }
        if (password == null || password.codePointCount(0, password.length) > MAX_PASSWORD_LENGTH) {
            return page(request, response, "Kontroller passordfeltet og prøv igjen.", 400)
        }
        if (!MessageDigest.isEqual(sha256(password.toByteArray(Charsets.UTF_8)), config.passwordDigest)) {
            log.warn("Access password login rejected")
            return page(request, response, "Feil passord. Prøv igjen.", 401)
        }
        val (name, secure) = cookieName(request)
        response.status = 303
        response.setHeader(HttpHeaders.LOCATION, "/")
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store")
        response.addHeader(HttpHeaders.SET_COOKIE,
            "$name=${issue(owner)}; HttpOnly; Max-Age=$SESSION_SECONDS; Path=/; SameSite=lax" + if (secure) "; Secure" else "")
    }

    /** The password from a one-field form, as `parse_qsl(strict_parsing=True, max_num_fields=1)` accepts it. */
    private fun form(raw: ByteArray): String? {
        val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(raw)).toString()
        val fields = text.split('&')
        if (fields.size != 1 || '=' !in fields[0]) return null
        val name = unquotePlus(fields[0].substringBefore('='))
        return if (name == "password") unquotePlus(fields[0].substringAfter('=')) else null
    }

    private fun page(request: HttpServletRequest, response: HttpServletResponse, message: String = "", status: Int = 200) {
        val error = if (message.isNotEmpty()) "<p id=\"error\" role=\"alert\">${escape(message)}</p>" else ""
        val describedBy = if (message.isNotEmpty()) " aria-describedby=\"error\"" else ""
        val html = """<!doctype html>
<html lang="nb"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Tilgang til demo | Transkribering</title>
<style>
* { box-sizing: border-box; } body { margin: 0; color: #262626; background: #fff;
font: 1rem/1.6 system-ui, sans-serif; } main { max-width: 32rem; margin: 3rem auto; padding: 1.5rem; }
h1 { font-size: 1.375rem; } label { display: block; font-weight: 600; }
input { width: 100%; padding: .6rem; border: 1px solid #6f6f6f; border-radius: 4px; font: inherit; }
button { margin-top: 1rem; padding: .6rem 1rem; background: #005aa8; color: #fff;
border: 0; border-radius: 4px; font: inherit; cursor: pointer; }
:focus-visible { outline: 3px solid #262626; outline-offset: 3px; }
[role=alert] { color: #ba3a26; }
</style></head><body><main>
<h1>Tilgang til demo</h1>
<p>Demoen skal bare brukes med syntetiske data. Ikke bruk personopplysninger eller ekte møteinnhold.</p>
<p>Skriv inn det delte passordet. Tilgangen varer i åtte timer.</p>
$error<form method="post" action="/login">
<label for="password">Passord</label>
<input id="password" name="password" type="password" autocomplete="current-password"
maxlength="$MAX_PASSWORD_LENGTH" required$describedBy>
<button type="submit">Åpne demoen</button></form>
</main></body></html>"""
        val body = html.toByteArray(Charsets.UTF_8)
        response.status = status
        response.contentType = "text/html; charset=utf-8"
        // no-referrer turns a browser form POST's Origin into null, which the origin check must reject.
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store")
        response.setHeader("Referrer-Policy", "same-origin")
        response.setHeader("X-Content-Type-Options", "nosniff")
        response.setHeader("Content-Security-Policy",
            "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'")
        response.setContentLength(body.size)
        if (request.method != "HEAD") response.outputStream.write(body)
    }

    private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&#x27;")
}

/** Registered after Entra ID authentication, so the login page and the cookie are bound to the employee. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
class PasswordGateFilter(environment: Environment, settings: Settings, json: JsonMapper) : OncePerRequestFilter() {
    private val gate = PasswordGate(PasswordGateConfig.from(environment::getProperty, settings.authRequired), settings, json)

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) =
        gate.filter(request, response, chain)
}
