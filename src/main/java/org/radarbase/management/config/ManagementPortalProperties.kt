package org.radarbase.management.config

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.ConstructorBinding

@ConfigurationProperties(prefix = "managementportal", ignoreUnknownFields = false)
data class ManagementPortalProperties @ConstructorBinding constructor(
    val identityServer: IdentityServer,
    val authServer: AuthServer,
    val mail: Mail,
    val frontend: Frontend,
    val oauth: Oauth,
    val common: Common,
    val catalogueServer: CatalogueServer,
    val account: Account ,
    val siteSettings: SiteSettings,
    val authorization: Authorization = Authorization(),
) {
    data class IdentityServer @ConstructorBinding constructor(
        val internal: Boolean = true,
        val publicUrl: String,
        val adminUrl: String,
        val adminEmail: String,
        val userActivationFlowType: String = "verification",
        val userActivationMethod: String = "code",
        /** Shared secret Kratos sends with every webhook call; required when [internal] is false. */
        val webhookApiKey: String? = null,
    )

    data class AuthServer @ConstructorBinding constructor(
        val internal: Boolean = true,
        val tokenUrl: String,
        val adminUrl: String,
        val authUrl: String,
        /** Full URL to a JWKS endpoint that publishes token verification keys. */
        val jwksUrl: String,
    )

    data class Mail @ConstructorBinding constructor(
        val from: String,
    )

    data class Frontend @ConstructorBinding constructor(
        val clientId: String,
        val clientSecret: String,
        val accessTokenValiditySeconds: Int,
        val refreshTokenValiditySeconds: Int,
        val sessionTimeout: Int,
        val audience: String,
        val scopes: List<String> = listOf()
    )

    data class Oauth @ConstructorBinding constructor(
        val requireAal2: Boolean,
        val clientsFile: String?,
        val signingKeyAlias: String,
        val checkingKeyAliases: List<String>?,
        val keyStorePassword: String,
        val metaTokenTimeout: String,
        val persistentMetaTokenTimeout: String,
        val enablePublicKeyVerifiers: Boolean,
    )

    data class Common @ConstructorBinding constructor(
        val baseUrl: String,
        val managementPortalBaseUrl: String,
        val privacyPolicyUrl: String,
        val adminPassword: String,
        val activationKeyTimeoutInSeconds: Int,
    )

    data class CatalogueServer @ConstructorBinding constructor(
        val enableAutoImport: Boolean,
        val serverUrl: String,
    )

    data class Account @ConstructorBinding constructor(
        val enableExposeToken: Boolean,
    )

    data class SiteSettings @ConstructorBinding constructor(
        val hiddenSubjectFields: List<String>,
    )

    /**
     * [backend] selects where permission decisions come from: `token` (default, token roles), `shadow`
     * (token roles decide, Keto is compared and differences logged) or `keto` (Keto decides). `shadow` and
     * `keto` need [Keto.readUrl].
     */
    data class Authorization @ConstructorBinding constructor(
        val backend: String = "token",
        val keto: Keto = Keto(),
    )

    /**
     * Keto endpoints. The sync relay runs only when [writeUrl] is set. [ownedRelations] ("Namespace#relation")
     * limits which tuples MP may write and delete; empty means all pairs MP's projector emits.
     */
    data class Keto @ConstructorBinding constructor(
        val readUrl: String? = null,
        var writeUrl: String? = null,
        val ownedRelations: Set<String> = emptySet(),
    )
}
