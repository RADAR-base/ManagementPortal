package org.radarbase.auth.authorization

import org.radarbase.auth.keto.KetoException
import org.radarbase.auth.keto.KetoObject
import org.radarbase.auth.keto.KetoReadClient
import org.radarbase.auth.keto.Ns
import org.radarbase.auth.token.RadarToken
import org.slf4j.LoggerFactory

/** The caller's Keto subject id: the MP login (`user_name` claim), else the token subject (spec 5.1). */
fun RadarToken.ketoSubjectId(): String? = username ?: subject

/** Maps radar-auth entity scopes to Keto objects (spec 5.1). */
object KetoObjects {
    private val UUID = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

    /**
     * The Keto object for [scope] in [entity], or null when the entity does not name it (or the
     * scope has no Keto object). MEASUREMENT is checked as SOURCE; with no source, on the subject.
     * A source that looks like a UUID is an MP source id, anything else a source name.
     */
    suspend fun forScope(entity: EntityDetails, scope: Permission.Entity, relations: EntityRelationService): KetoObject? =
        when (scope) {
            Permission.Entity.ORGANIZATION -> (entity.organization ?: entity.project?.let { relations.findOrganizationOfProject(it) })
                ?.let { KetoObject(Ns.ORGANIZATION, it) }
            Permission.Entity.PROJECT -> entity.project?.let { KetoObject(Ns.PROJECT, it) }
            Permission.Entity.SUBJECT -> entity.subject?.let { KetoObject(Ns.SUBJECT, it) }
            Permission.Entity.SOURCE, Permission.Entity.MEASUREMENT -> entity.source
                ?.let { if (UUID.matches(it)) KetoObject.sourceById(it) else KetoObject.sourceByName(it) }
                ?: entity.subject?.let { KetoObject(Ns.SUBJECT, it) }
            Permission.Entity.USER -> entity.user?.let { KetoObject(Ns.USER, it) }
            else -> null
        }
}

/**
 * Answers [hasPermission] from Keto (spec 5.2); every other question from [tokenOracle], i.e.
 * from token roles (spec 5.3). Keto errors deny.
 */
class KetoAuthorizationOracle(
    private val keto: KetoReadClient,
    private val relations: EntityRelationService,
    private val tokenOracle: AuthorizationOracle = MPAuthorizationOracle(relations),
) : AuthorizationOracle {
    override suspend fun hasPermission(
        identity: RadarToken,
        permission: Permission,
        entity: EntityDetails,
        entityScope: Permission.Entity,
    ): Boolean {
        // 1. token scope gate; 2. client credentials: both unchanged, no Keto call
        if (permission.scope() !in identity.scopes) return false
        if (identity.isClientCredentials) return true
        val caller = identity.ketoSubjectId() ?: return false
        return try {
            // 3. global roles first; a global entity stops here
            if (keto.check(KetoObject.PLATFORM, permission.name, caller)) return true
            val minimum = entity.minimumEntityOrNull() ?: return false
            // 4. the minimum entity's object and the scope's object (if the entity reaches it); all must allow
            val objects = listOf(minimum, entityScope).distinct()
                .mapNotNull { KetoObjects.forScope(entity, it, relations) }
                .distinct()
            objects.isNotEmpty() && objects.all { keto.check(it, permission.name, caller) }
        } catch (ex: KetoException) {
            // 5. fail closed; KetoException messages carry no ids
            logger.error("authz_keto_error permission={} scope={} caller={} error={}", permission.name, entityScope, caller, ex.message)
            false
        }
    }

    override fun hasScope(identity: RadarToken, permission: Permission) = tokenOracle.hasScope(identity, permission)

    override fun referentsByScope(identity: RadarToken, permission: Permission) = tokenOracle.referentsByScope(identity, permission)

    override fun Collection<RoleAuthority>.mayBeGranted(permission: Permission) = with(tokenOracle) { mayBeGranted(permission) }

    override fun RoleAuthority.mayBeGranted(permission: Permission) = with(tokenOracle) { mayBeGranted(permission) }

    companion object {
        private val logger = LoggerFactory.getLogger(KetoAuthorizationOracle::class.java)
    }
}
