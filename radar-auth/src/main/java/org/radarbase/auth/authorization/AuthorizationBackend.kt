package org.radarbase.auth.authorization

import org.radarbase.auth.keto.KetoReadClient
import java.net.URI
import java.net.URISyntaxException

/** Where [AuthorizationOracle.hasPermission] decisions come from (spec 5.2). */
enum class AuthorizationBackend {
    /** Token roles ([MPAuthorizationOracle]), the default. */
    TOKEN,

    /** Token roles decide; Keto runs alongside and only logs differences. */
    SHADOW,

    /** Keto decides. */
    KETO,
}

object AuthorizationOracles {
    /**
     * The oracle for [backend]; SHADOW and KETO need an http(s) [ketoReadUrl] with a host, else
     * [IllegalArgumentException]. A SHADOW oracle is [AutoCloseable]: close it on shutdown.
     */
    fun create(backend: AuthorizationBackend, relations: EntityRelationService, ketoReadUrl: String?): AuthorizationOracle {
        val token = MPAuthorizationOracle(relations)
        if (backend == AuthorizationBackend.TOKEN) return token
        require(!ketoReadUrl.isNullOrBlank()) { "Authorization backend $backend needs a Keto read URL" }
        val uri = try {
            URI(ketoReadUrl)
        } catch (ex: URISyntaxException) {
            throw IllegalArgumentException("Keto read URL is malformed", ex)
        }
        require(uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrBlank()) {
            "Keto read URL must be an http(s) URL with a host"
        }
        val keto = KetoAuthorizationOracle(KetoReadClient(ketoReadUrl), relations, token)
        return if (backend == AuthorizationBackend.SHADOW) ShadowAuthorizationOracle(token, keto) else keto
    }
}
