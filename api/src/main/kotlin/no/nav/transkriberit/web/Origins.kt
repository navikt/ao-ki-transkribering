package no.nav.transkriberit.web

import jakarta.servlet.http.HttpServletRequest
import no.nav.transkriberit.config.Settings
import org.springframework.http.HttpHeaders

/**
 * Browser Origin check shared by feedback and the password gate (`check_origin` in frontend/feedback.py).
 * Authenticated non-browser clients send no Origin and pass. Deployed apps need an explicit allowlist,
 * because TLS termination and proxy host rewrites make the request host untrustworthy.
 */
fun originAllowed(request: HttpServletRequest, settings: Settings): Boolean {
    val origin = request.getHeader(HttpHeaders.ORIGIN)?.trimEnd('/') ?: return true
    if (settings.feedbackAllowedOrigins.isNotEmpty()) return origin in settings.feedbackAllowedOrigins
    return !settings.deployed && origin == "${request.scheme}://${request.getHeader(HttpHeaders.HOST) ?: request.serverName}"
}
