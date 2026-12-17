package no.nav.transkriberit.auth

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import no.nav.transkriberit.config.Settings
import no.nav.transkriberit.web.errorBody
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import tools.jackson.databind.json.JsonMapper

/** Every request except the NAIS probes needs an active Entra ID token, checked through Texas. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
class EntraAuthFilter(
    private val settings: Settings,
    private val introspector: TokenIntrospector,
    private val json: JsonMapper,
) : OncePerRequestFilter() {

    override fun shouldNotFilter(request: HttpServletRequest) =
        !settings.authRequired || (request.method in setOf("GET", "HEAD") && request.requestURI in PROBES)

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val headers = request.getHeaders(HttpHeaders.AUTHORIZATION).toList()
        val parts = if (headers.size == 1) headers[0].trim().split(Regex("\\s+")) else emptyList()
        var unavailable = false
        var claims: Claims? = null
        if (parts.size == 2 && parts[0].equals("bearer", ignoreCase = true)) {
            try {
                claims = introspector.introspect(parts[1])
                unavailable = claims["active"] !is Boolean
            } catch (_: Exception) {
                // Never log the token or the introspection response.
                unavailable = true
            }
        }

        if (!unavailable && claims?.get("active") == true) {
            request.setAttribute(CLAIMS_ATTRIBUTE, claims)
            chain.doFilter(request, response)
            return
        }

        response.status = if (unavailable) 503 else 401
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store")
        if (!unavailable) response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
        response.contentType = MediaType.APPLICATION_JSON_VALUE
        response.characterEncoding = "UTF-8"
        json.writeValue(response.writer, errorBody(if (unavailable) "Innlogging kunne ikke kontrolleres" else "Innlogging kreves"))
    }

    private companion object {
        val PROBES = setOf("/isAlive", "/isReady")
    }
}
