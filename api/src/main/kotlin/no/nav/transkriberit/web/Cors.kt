package no.nav.transkriberit.web

import no.nav.transkriberit.config.Settings
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.web.cors.CorsConfiguration
import org.springframework.web.cors.UrlBasedCorsConfigurationSource
import org.springframework.web.filter.CorsFilter

/**
 * Lets the web app call the API from its own origin when `WEB_ALLOWED_ORIGINS` is set. The filter runs
 * first, so preflights are answered before authentication and the password gate, as in frontend/app.py.
 */
@Configuration
class WebCorsConfiguration {
    @Bean
    fun corsFilter(settings: Settings): FilterRegistrationBean<CorsFilter> {
        val source = UrlBasedCorsConfigurationSource()
        if (settings.webAllowedOrigins.isNotEmpty()) {
            source.registerCorsConfiguration("/**", CorsConfiguration().apply {
                allowedOrigins = settings.webAllowedOrigins
                allowCredentials = true
                addAllowedMethod("*")
                addAllowedHeader("*")
                addExposedHeader("X-Access-Password-Required")
            })
        }
        return FilterRegistrationBean(CorsFilter(source)).apply {
            order = Ordered.HIGHEST_PRECEDENCE
            isEnabled = settings.webAllowedOrigins.isNotEmpty()
        }
    }
}
