package no.nav.transkriberit.metrics

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import no.nav.transkriberit.diagnostics.Diagnostics
import org.slf4j.event.Level
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.servlet.HandlerMapping
import java.time.Duration

/** HTTP metrics labelled by route template, never by path, query, headers or parameter values. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
class HttpMetricsFilter(private val metrics: Metrics) : OncePerRequestFilter() {

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val started = System.nanoTime()
        metrics.httpInflight.incrementAndGet()
        var status = 500
        try {
            chain.doFilter(request, response)
            status = response.status
        } finally {
            metrics.httpInflight.decrementAndGet()
            val method = request.method.takeIf { it in METHODS } ?: "OTHER"
            val route = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE) as? String
            val label = if (route == null || route == "/**" || route.startsWith("/error")) "unmatched" else route
            val elapsed = Duration.ofNanos(System.nanoTime() - started)
            metrics.httpResponse(method, label, status, elapsed)
            if (label !in setOf("/isAlive", "/isReady")) {
                Diagnostics.event(
                    "http.response_completed", if (status >= 500) Level.WARN else Level.INFO,
                    "method" to method, "route" to label, "status" to status,
                    "elapsed_s" to Math.round(elapsed.toNanos() / 1_000_000.0) / 1000.0,
                )
            }
        }
    }

    private companion object {
        val METHODS = setOf("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
    }
}
