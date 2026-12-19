package org.radarbase.management.service

import kotlinx.coroutines.runBlocking
import org.radarbase.auth.authorization.*
import org.radarbase.auth.token.RadarToken
import org.radarbase.management.security.NotAuthorizedException
import org.slf4j.LoggerFactory
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Service
import java.util.*
import java.util.function.Consumer

@Service
class AuthService(
    private val oracle: AuthorizationOracle,
) {
    /**
     * Lazily retrieves the RadarToken from the current security context.
     */
    private val token: RadarToken?
        get() = SecurityContextHolder.getContext()
            .authentication
            ?.credentials as? RadarToken

    /**
     * Check whether the current user has the given [permission] scope.
     * @throws NotAuthorizedException if identity does not have scope
     */
    @Throws(NotAuthorizedException::class)
    fun checkScope(permission: Permission) {
        val token = token ?: throw NotAuthorizedException("User without authentication does not have permission.")

        if (!oracle.hasScope(token, permission)) {
            log.warn("Denied scope {} for subject {}", permission.name, token.subject)
            throw NotAuthorizedException("Missing required permission ${permission.name}")
        }
    }

    /**
     * Check whether the current user has [permission] on a given entity built by [builder].
     * If builder is null, checks for global permission.
     * @throws NotAuthorizedException if identity does not have permission
     */
    @JvmOverloads
    @Throws(NotAuthorizedException::class)
    fun checkPermission(
        permission: Permission,
        builder: Consumer<EntityDetails>? = null,
        scope: Permission.Entity = permission.entity,
    ) {
        val token = token ?: throw NotAuthorizedException("User without authentication does not have permission.")

        val entity = builder?.let { entityDetailsBuilder(it) } ?: EntityDetails.global

        val hasPermission = runBlocking {
            oracle.hasPermission(token, permission, entity, scope)
        }

        if (!hasPermission) {
            log.warn("Denied {} on scope {} for subject {}", permission.name, scope, token.subject)
            throw NotAuthorizedException("Missing required permission ${permission.name}")
        }
    }

    /** Whether the caller is the user with [login] (the caller's Keto subject id: user_name, else sub). */
    fun isCurrentUser(login: String?): Boolean = login != null && token?.ketoSubjectId() == login

    /**
     * Returns the referents this token has access to for a given permission.
     */
    fun referentsByScope(permission: Permission): AuthorityReferenceSet {
        val token = token ?: return AuthorityReferenceSet()
        return oracle.referentsByScope(token, permission)
    }

    /**
     * Whether a role may be granted a given permission.
     */
    fun mayBeGranted(role: RoleAuthority, permission: Permission): Boolean = with(oracle) {
        role.mayBeGranted(permission)
    }

    private companion object {
        private val log = LoggerFactory.getLogger(AuthService::class.java)
    }
}
