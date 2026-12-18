package org.radarbase.auth.keto

/** Platform-wide facts: logins holding SYS_ADMIN. */
data class PlatformFacts(val sysAdminLogins: Set<String>)

/** An organization, its ORGANIZATION_ADMIN logins and the names of its projects. */
data class OrganizationFacts(val name: String, val adminLogins: Set<String>, val projectNames: Set<String>)

/** A project, its organization (null for legacy projects) and its staff role holders by role. Every project links the platform. */
data class ProjectFacts(
    val name: String,
    val organization: String?,
    val admins: Set<String>,
    val owners: Set<String>,
    val affiliates: Set<String>,
    val analysts: Set<String>,
)

/**
 * A participant: every project where it holds PARTICIPANT or INACTIVE_PARTICIPANT, the project
 * of its active PARTICIPANT role (null when it has none), and whether MP marked it [removed]
 * (discontinued), which ends its personal access.
 */
data class SubjectFacts(val login: String, val projects: Set<String>, val activeProject: String?, val removed: Boolean = false)

/** A source by MP source id and source name, with its subject and/or project. */
data class SourceFacts(val sourceId: String, val sourceName: String, val subjectLogin: String?, val project: String?)

/** An MP user with the organizations and projects where it holds a staff role. */
data class UserFacts(val login: String, val organizations: Set<String>, val projects: Set<String>)

/**
 * Projects MP facts to the Keto relation tuples owned by that entity's object(s).
 * Relations match the classes of the generated OPL ([KetoOplGenerator]).
 *
 * The output is the complete desired state of each object: a sync must delete every other tuple
 * on that object, including any whose relation is not produced here (such as the never-written
 * `nobody` relation or a permit name), because Keto honours direct tuples on any relation.
 * Blank ids throw [IllegalArgumentException].
 */
object KetoTupleProjector {
    fun tuples(f: PlatformFacts): Set<RelationTuple> = users(KetoObject.PLATFORM, "sys_admins", f.sysAdminLogins)

    fun tuples(f: OrganizationFacts): Set<RelationTuple> {
        val o = obj(Ns.ORGANIZATION, f.name)
        return users(o, "admins", f.adminLogins) + links(o, "projects", Ns.PROJECT, f.projectNames)
    }

    fun tuples(f: ProjectFacts): Set<RelationTuple> {
        val p = obj(Ns.PROJECT, f.name)
        return setOf(RelationTuple(p, "platform", subjectSet = SubjectSet(Ns.PLATFORM, KetoObject.PLATFORM.id))) +
            links(p, "organization", Ns.ORGANIZATION, setOfNotNull(f.organization)) +
            users(p, "admins", f.admins) +
            users(p, "owners", f.owners) +
            users(p, "affiliates", f.affiliates) +
            users(p, "analysts", f.analysts)
    }

    /** Only the active project grants writes; former projects keep read access (`former_projects`). */
    fun tuples(f: SubjectFacts): Set<RelationTuple> {
        val s = obj(Ns.SUBJECT, f.login)
        val active = setOfNotNull(f.activeProject)
        val self = if (f.activeProject != null && !f.removed) users(s, "self", setOf(f.login)) else emptySet()
        return links(s, "project", Ns.PROJECT, active) + links(s, "former_projects", Ns.PROJECT, f.projects - active) + self
    }

    fun tuples(f: SourceFacts): Set<RelationTuple> =
        setOf(KetoObject.sourceById(valid(f.sourceId)), KetoObject.sourceByName(valid(f.sourceName))).flatMapTo(HashSet()) { s ->
            if (f.subjectLogin != null) {
                links(s, "subject", Ns.SUBJECT, setOf(f.subjectLogin))
            } else {
                // spec 5.1: the project link is only for sources assigned to a project without a subject
                links(s, "project", Ns.PROJECT, setOfNotNull(f.project))
            }
        }

    fun tuples(f: UserFacts): Set<RelationTuple> {
        val u = obj(Ns.USER, f.login)
        return links(u, "organizations", Ns.ORGANIZATION, f.organizations) +
            links(u, "projects", Ns.PROJECT, f.projects)
    }

    private fun valid(id: String): String = id.also { require(it.isNotBlank()) { "Keto ids must not be blank" } }

    private fun obj(namespace: String, id: String) = KetoObject(namespace, valid(id))

    private fun users(obj: KetoObject, relation: String, logins: Set<String>): Set<RelationTuple> =
        logins.mapTo(HashSet()) { RelationTuple(obj, relation, subjectId = valid(it)) }

    private fun links(obj: KetoObject, relation: String, namespace: String, ids: Set<String>): Set<RelationTuple> =
        ids.mapTo(HashSet()) { RelationTuple(obj, relation, subjectSet = SubjectSet(namespace, valid(it))) }
}
