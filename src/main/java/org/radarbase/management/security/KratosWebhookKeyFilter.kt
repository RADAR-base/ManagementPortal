package org.radarbase.management.security

import org.radarbase.management.config.ManagementPortalProperties
import org.radarbase.management.config.annotations.IdentityServerDisabled
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.core.Ordered
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.web.filter.OncePerRequestFilter
import java.security.MessageDigest
import javax.servlet.FilterChain
import javax.servlet.http.HttpServletRequest
import javax.servlet.http.HttpServletResponse

/**
 * The only authentication of every /api/webhook path (Spring Security ignores them all): Kratos sends the
 * shared secret as the value of the `Authorization` header, which Kratos redacts in its logs (R85, R90).
 * Refuses to be built with a blank, placeholder or short key.
 */
class KratosWebhookKeyFilter(key: String?) : OncePerRequestFilter() {
    private val digest: ByteArray = sha256(
        key?.takeIf { it.length >= MIN_KEY_LENGTH && it.all { c -> c.code in 0x21..0x7e } && !it.trim().startsWith(PLACEHOLDER_PREFIX, ignoreCase = true) }
            ?: throw IllegalStateException(
                "managementportal.identityServer.webhookApiKey (MANAGEMENTPORTAL_IDENTITYSERVER_WEBHOOKAPIKEY) " +
                    "must be set to a random secret of at least $MIN_KEY_LENGTH printable ASCII characters without whitespace (not a '$PLACEHOLDER_PREFIX' " +
                    "placeholder) when the Kratos webhooks are enabled (managementportal.identityServer.internal=false); " +
                    "Kratos must send it as the Authorization header."
            )
    )

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        // timing-safe: both sides are hashed to the same length before the constant-time compare
        val key = request.getHeader(HttpHeaders.AUTHORIZATION)
        if (key == null || !MessageDigest.isEqual(sha256(key), digest)) {
            response.status = HttpStatus.UNAUTHORIZED.value()
        } else {
            chain.doFilter(request, response)
        }
    }

    companion object {
        const val URL_PATTERN = "/api/webhook/*"
        const val MIN_KEY_LENGTH = 32
        private const val PLACEHOLDER_PREFIX = "change-me"
        private fun sha256(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    }
}

@IdentityServerDisabled
class KratosWebhookKeyFilterConfiguration {
    @Bean
    fun kratosWebhookKeyFilter(properties: ManagementPortalProperties) =
        FilterRegistrationBean(KratosWebhookKeyFilter(properties.identityServer.webhookApiKey)).apply {
            addUrlPatterns(KratosWebhookKeyFilter.URL_PATTERN)
            order = Ordered.HIGHEST_PRECEDENCE
        }
}
