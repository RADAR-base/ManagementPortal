package org.radarbase.auth.authorization

import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.radarbase.auth.token.RadarToken
import org.slf4j.LoggerFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Returns [primary]'s decisions. Each [hasPermission] also starts [shadow] in the background,
 * capped at [timeout], and logs `authz_shadow_mismatch` when it disagrees or `authz_shadow_error`
 * when it fails or times out (spec 5.2). The caller never waits for the shadow, and the shadow
 * runs on its own scope, so it holds no request thread. Logs carry ids only.
 */
class ShadowAuthorizationOracle(
    private val primary: AuthorizationOracle,
    private val shadow: AuthorizationOracle,
    private val timeout: Duration = 200.milliseconds,
) : AuthorizationOracle {
    override suspend fun hasPermission(
        identity: RadarToken,
        permission: Permission,
        entity: EntityDetails,
        entityScope: Permission.Entity,
    ): Boolean {
        // EntityDetails is mutable (MPAuthorizationOracle fills in the organization): give each its own copy
        val logged = entity.copy()
        val shadowDecision = scope.async {
            withTimeout(timeout) { shadow.hasPermission(identity, permission, entity.copy(), entityScope) }
        }
        val decision = try {
            primary.hasPermission(identity, permission, entity, entityScope)
        } catch (ex: Throwable) {
            shadowDecision.cancel()
            throw ex
        }
        scope.launch {
            val other = try {
                shadowDecision.await()
            } catch (ex: Throwable) {
                // exception type only: a message could carry anything
                logger.warn(
                    "authz_shadow_error permission={} scope={} organization={} project={} subject={} source={} user={} caller={} primary={} error={}",
                    permission.name, entityScope, logged.organization, logged.project, logged.subject, logged.source, logged.user,
                    identity.ketoSubjectId(), decision, ex.javaClass.simpleName,
                )
                return@launch
            }
            if (other != decision) {
                logger.warn(
                    "authz_shadow_mismatch permission={} scope={} organization={} project={} subject={} source={} user={} caller={} primary={} shadow={}",
                    permission.name, entityScope, logged.organization, logged.project, logged.subject, logged.source, logged.user,
                    identity.ketoSubjectId(), decision, other,
                )
            }
        }
        return decision
    }

    override fun hasScope(identity: RadarToken, permission: Permission) = primary.hasScope(identity, permission)

    override fun referentsByScope(identity: RadarToken, permission: Permission) = primary.referentsByScope(identity, permission)

    override fun Collection<RoleAuthority>.mayBeGranted(permission: Permission) = with(primary) { mayBeGranted(permission) }

    override fun RoleAuthority.mayBeGranted(permission: Permission) = with(primary) { mayBeGranted(permission) }

    companion object {
        private val logger = LoggerFactory.getLogger(ShadowAuthorizationOracle::class.java)

        // shortcut: process-wide and never closed; shadow jobs end within the timeout anyway
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineName("authz-shadow"))
    }
}
