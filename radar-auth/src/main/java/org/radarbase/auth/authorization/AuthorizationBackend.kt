package org.radarbase.auth.authorization

import org.radarbase.auth.keto.KetoReadClient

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
    /** The oracle for [backend]; SHADOW and KETO need [ketoReadUrl] (else [IllegalArgumentException]). */
    fun create(backend: AuthorizationBackend, relations: EntityRelationService, ketoReadUrl: String?): AuthorizationOracle {
        val token = MPAuthorizationOracle(relations)
        if (backend == AuthorizationBackend.TOKEN) return token
        require(!ketoReadUrl.isNullOrBlank()) { "Authorization backend $backend needs a Keto read URL" }
        val keto = KetoAuthorizationOracle(KetoReadClient(ketoReadUrl), relations, token)
        return if (backend == AuthorizationBackend.SHADOW) ShadowAuthorizationOracle(token, keto) else keto
    }
}
