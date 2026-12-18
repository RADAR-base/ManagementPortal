package org.radarbase.auth.authorization

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.radarbase.auth.keto.KetoException
import org.radarbase.auth.keto.KetoObject
import org.radarbase.auth.keto.KetoReadClient
import org.radarbase.auth.keto.Ns
import org.radarbase.auth.keto.SubjectSet
import org.radarbase.auth.token.RadarToken
import org.slf4j.LoggerFactory

/** The caller's Keto subject id: the MP login (`user_name` claim), else the token subject (spec 5.1); blank counts as absent. */
fun RadarToken.ketoSubjectId(): String? = username?.takeIf { it.isNotBlank() } ?: subject?.takeIf { it.isNotBlank() }

/**
 * A value for a key=value log line: email-shaped values are `<redacted>`; values that
 * could forge keys or lines (space, `=`, quote, backslash, control or line-separator characters)
 * are quoted and escaped.
 */
internal fun logValue(v: Any?): String {
    val s = v?.toString() ?: return "null"
    if ('@' in s) return "<redacted>"
    fun unsafe(c: Char) = c.isISOControl() || c == ' ' || c == ' '
    if (s.isNotEmpty() && s.none { it.isWhitespace() || it == '=' || it == '"' || it == '\\' || unsafe(it) }) return s
    return buildString {
        append('"')
        s.forEach { c ->
            when {
                c == '"' || c == '\\' -> append('\\').append(c)
                c == '\n' -> append("\\n")
                c == '\r' -> append("\\r")
                unsafe(c) -> append("\\u%04x".format(c.code))
                else -> append(c)
            }
        }
        append('"')
    }
}

/** Maps radar-auth entity scopes to Keto objects (spec 5.1). */
object KetoObjects {
    private val UUID = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

    /** A source value that looks like a UUID is an MP source id (canonical lower case), anything else a source name. */
    fun source(value: String): KetoObject =
        if (UUID.matches(value)) KetoObject.sourceById(value.lowercase()) else KetoObject.sourceByName(value)

    /**
     * The Keto object for [scope] in [entity], or null when the entity does not name it (or the
     * scope has no Keto object). MEASUREMENT is checked as SOURCE; with no source, on the subject.
     */
    suspend fun forScope(entity: EntityDetails, scope: Permission.Entity, relations: EntityRelationService): KetoObject? =
        when (scope) {
            Permission.Entity.ORGANIZATION -> (entity.organization ?: entity.project?.let { relations.findOrganizationOfProject(it) })
                ?.let { KetoObject(Ns.ORGANIZATION, it) }
            Permission.Entity.PROJECT -> entity.project?.let { KetoObject(Ns.PROJECT, it) }
            Permission.Entity.SUBJECT -> entity.subject?.let { KetoObject(Ns.SUBJECT, it) }
            Permission.Entity.SOURCE, Permission.Entity.MEASUREMENT -> entity.source?.let { source(it) }
                ?: entity.subject?.let { KetoObject(Ns.SUBJECT, it) }
            Permission.Entity.USER -> entity.user?.let { KetoObject(Ns.USER, it) }
            else -> null
        }
}

/**
 * Answers [hasPermission], [hasScope] and [referentsByScope] from Keto (spec 5.2); which
 * roles may be granted a permission from [tokenOracle]'s static role table, the one the OPL is
 * generated from (spec 5.3). Keto errors deny.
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
            // 4. the minimum entity's object and the scope's object (if the entity reaches it), plus
            //    the named ancestry; every check must allow. A named user must not hide the
            //    other named entities: the most specific one is checked too, so the
            //    user-only check applies only when the user is all that is named.
            val named = entity.copy(user = null).minimumEntityOrNull()
            val objects = listOfNotNull(minimum, named, entityScope).distinct()
                .mapNotNull { KetoObjects.forScope(entity, it, relations) }
                .distinct()
            if (objects.isEmpty()) return false
            val checks = objects.map { o -> suspend { keto.check(o, permission.name, caller) } } + ancestry(entity)
            coroutineScope { checks.map { async { it() } }.awaitAll() }.all { it }
        } catch (ex: KetoException) {
            // 5. fail closed; KetoException messages carry no ids
            logger.error("authz_keto_error permission={} scope={} caller={} error={}", permission.name, entityScope, logValue(caller), logValue(ex.message))
            false
        }
    }

    /**
     * every ancestor the entity names must be the stored one. Keto follows stored ancestry,
     * while a caller may act on the named one (e.g. move a subject into the named project).
     */
    private fun ancestry(entity: EntityDetails): List<suspend () -> Boolean> {
        val organization = entity.organization
        val project = entity.project
        val subject = entity.subject
        val source = entity.source
        return listOfNotNull(
            if (source != null && subject != null) {
                suspend { keto.check(KetoObjects.source(source), "subject", SubjectSet(Ns.SUBJECT, subject)) }
            } else {
                null
            },
            if (subject != null && project != null) {
                suspend {
                    val s = KetoObject(Ns.SUBJECT, subject)
                    val p = SubjectSet(Ns.PROJECT, project)
                    keto.check(s, "project", p) || keto.check(s, "former_projects", p)
                }
            } else {
                null
            },
            if (project != null && organization != null) {
                suspend { keto.check(KetoObject(Ns.PROJECT, project), "organization", SubjectSet(Ns.ORGANIZATION, organization)) }
            } else {
                null
            },
            // an ancestor named above an unnamed link: resolve the link from the stored tuples
            if (source != null && subject == null && project != null) {
                suspend { project in storedProjects(KetoObjects.source(source)) }
            } else {
                null
            },
            if (source != null && subject == null && project == null && organization != null) {
                suspend { inOrganization(storedProjects(KetoObjects.source(source)), organization) }
            } else {
                null
            },
            if (subject != null && project == null && organization != null) {
                suspend { inOrganization(storedProjects(KetoObject(Ns.SUBJECT, subject)), organization) }
            } else {
                null
            },
        )
    }

    // shortcut: each unnamed link costs 1-2 extra Keto list calls and one check per stored project; fine for shadow mode, cache or batch before enforcement.
    /** The stored projects of a Subject (current and former) or of a Source (its subject's, else its own). */
    private suspend fun storedProjects(o: KetoObject): Set<String> = keto.list(o).flatMapTo(HashSet()) { t ->
        val set = t.subjectSet
        when {
            set == null -> emptySet()
            set.namespace == Ns.PROJECT && t.relation in PROJECT_LINKS -> setOf(set.id)
            o.namespace == Ns.SOURCE && set.namespace == Ns.SUBJECT && t.relation == "subject" -> storedProjects(KetoObject(Ns.SUBJECT, set.id))
            else -> emptySet()
        }
    }

    private suspend fun inOrganization(projects: Set<String>, organization: String) =
        projects.any { keto.check(KetoObject(Ns.PROJECT, it), "organization", SubjectSet(Ns.ORGANIZATION, organization)) }

    /** The token scope gate, then whether Keto (or the caller's own participant roles) grants [permission] anywhere. */
    override fun hasScope(identity: RadarToken, permission: Permission): Boolean {
        if (permission.scope() !in identity.scopes) return false
        if (identity.isClientCredentials) return true
        return referentsByScope(identity, permission).run { global || !isEmpty() || personalProjects.isNotEmpty() }
    }

    /**
     * Where the caller has [permission], answered from Keto: global from the platform object,
     * organizations and projects by checking every known one, so grants reached through
     * subject sets count. Personal projects (participants acting on their own data) still come
     * from token roles. Keto errors deny.
     */
    override fun referentsByScope(identity: RadarToken, permission: Permission): AuthorityReferenceSet {
        if (identity.isClientCredentials) return AuthorityReferenceSet(global = true)
        val personal = tokenOracle.referentsByScope(identity, permission).personalProjects
        val caller = identity.ketoSubjectId() ?: return AuthorityReferenceSet(personalProjects = personal)
        return runBlocking {
            try {
                if (keto.check(KetoObject.PLATFORM, permission.name, caller)) {
                    return@runBlocking AuthorityReferenceSet(global = true, personalProjects = personal)
                }
                coroutineScope {
                    val orgs = async { ids(Ns.ORGANIZATION, relations.organizationNames(), permission, caller) }
                    val projects = async { ids(Ns.PROJECT, relations.projectNames(), permission, caller) }
                    AuthorityReferenceSet(organizations = orgs.await(), projects = projects.await(), personalProjects = personal)
                }
            } catch (ex: KetoException) {
                logger.error("authz_keto_error permission={} scope=referents caller={} error={}", permission.name, logValue(caller), logValue(ex.message))
                AuthorityReferenceSet(personalProjects = personal)
            }
        }
    }

    private suspend fun ids(ns: String, names: Collection<String>, permission: Permission, caller: String): Set<String> =
        keto.checkAll(names.map { KetoObject(ns, it) }, permission.name, caller).mapTo(mutableSetOf()) { it.id }

    override fun Collection<RoleAuthority>.mayBeGranted(permission: Permission) = with(tokenOracle) { mayBeGranted(permission) }

    override fun RoleAuthority.mayBeGranted(permission: Permission) = with(tokenOracle) { mayBeGranted(permission) }

    companion object {
        private val logger = LoggerFactory.getLogger(KetoAuthorizationOracle::class.java)
        private val PROJECT_LINKS = setOf("project", "former_projects")
    }
}
