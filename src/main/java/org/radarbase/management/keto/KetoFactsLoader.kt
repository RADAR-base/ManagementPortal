package org.radarbase.management.keto

import org.radarbase.auth.authorization.RoleAuthority
import org.radarbase.auth.keto.OrganizationFacts
import org.radarbase.auth.keto.PlatformFacts
import org.radarbase.auth.keto.ProjectFacts
import org.radarbase.auth.keto.SourceFacts
import org.radarbase.auth.keto.SubjectFacts
import org.radarbase.auth.keto.UserFacts
import org.radarbase.management.domain.Project
import org.radarbase.management.domain.Source
import org.radarbase.management.domain.Subject
import org.radarbase.management.domain.User
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.util.UUID
import javax.persistence.EntityManager

/** Reads the facts the Keto projector needs from MP's database. A null result means the entity is gone. */
@Component
@Transactional(readOnly = true)
class KetoFactsLoader(private val em: EntityManager) {
    fun organization(name: String): OrganizationFacts? {
        if (strings("select o.name from Organization o where o.name = :n", "n" to name).isEmpty()) return null
        return OrganizationFacts(
            name,
            holders(RoleAuthority.ORGANIZATION_ADMIN, "organization.name", name),
            projectsOfOrganization(name).toSet(),
        )
    }

    fun project(name: String): ProjectFacts? {
        val project = em.createQuery("select p from Project p left join fetch p.organization where p.projectName = :n", Project::class.java)
            .setParameter("n", name).resultList.firstOrNull() ?: return null
        fun holders(role: RoleAuthority) = holders(role, "project.projectName", name)
        return ProjectFacts(
            name, project.organization?.name,
            holders(RoleAuthority.PROJECT_ADMIN), holders(RoleAuthority.PROJECT_OWNER),
            holders(RoleAuthority.PROJECT_AFFILIATE), holders(RoleAuthority.PROJECT_ANALYST),
        )
    }

    /** `activeProject` comes from the PARTICIPANT role, not MP's associatedProject (R29). */
    fun subject(login: String): SubjectFacts? {
        val subject = em.createQuery("select s from Subject s join s.user u where u.login = :l", Subject::class.java)
            .setParameter("l", login).resultList.firstOrNull() ?: return null
        val roles = subject.user?.roles.orEmpty()
        fun projects(role: RoleAuthority) = roles.filter { it.authority?.name == role.authority }.mapNotNull { it.project?.projectName }
        val participant = projects(RoleAuthority.PARTICIPANT)
        return SubjectFacts(
            login,
            (participant + projects(RoleAuthority.INACTIVE_PARTICIPANT)).toSet(),
            participant.firstOrNull(),
            subject.removed,
        )
    }

    fun source(id: String): SourceFacts? {
        val uuid = runCatching { UUID.fromString(id) }.getOrNull() ?: return null
        val source = em.createQuery("select s from Source s where s.sourceId = :id", Source::class.java)
            .setParameter("id", uuid).resultList.firstOrNull()?.takeUnless { it.deleted } ?: return null
        return SourceFacts(uuid.toString(), source.sourceName!!, source.subject?.user?.login, source.project?.projectName)
    }

    fun user(login: String): UserFacts? {
        val user = em.createQuery("select u from User u where u.login = :l", User::class.java)
            .setParameter("l", login).resultList.firstOrNull() ?: return null
        val staff = user.roles.filter { it.authority?.name !in PERSONAL_AUTHORITIES }
        return UserFacts(login, staff.mapNotNull { it.organization?.name }.toSet(), staff.mapNotNull { it.project?.projectName }.toSet())
    }

    fun platform() = PlatformFacts(
        strings(
            "select u.login from User u join u.roles r where r.authority.name = :a",
            "a" to RoleAuthority.SYS_ADMIN.authority,
        ).toSet(),
    )

    fun organizationNames() = strings("select o.name from Organization o")
    fun projectNames() = strings("select p.projectName from Project p")
    fun subjectLogins() = strings("select u.login from Subject s join s.user u")
    fun userLogins() = strings("select u.login from User u")
    fun sourceIds() = uuids("select s.sourceId from Source s where s.deleted = false")

    /** Soft-deleted sources as (id, name): their Keto tuples must be cleared by resync too. */
    fun deletedSources(): List<Pair<String, String?>> =
        em.createQuery("select s.sourceId, s.sourceName from Source s where s.deleted = true", Array<Any?>::class.java)
            .resultList.map { it[0].toString() to it[1] as String? }

    fun projectsOfOrganization(name: String) = strings("select p.projectName from Project p where p.organization.name = :n", "n" to name)
    fun loginsWithRoleInOrganization(name: String) =
        strings("select distinct u.login from User u join u.roles r where r.organization.name = :n", "n" to name)
    fun loginsWithRoleInProject(name: String) =
        strings("select distinct u.login from User u join u.roles r where r.project.projectName = :n", "n" to name)
    fun sourcesOfProject(name: String) =
        uuids("select s.sourceId from Source s where s.project.projectName = :n and s.deleted = false", "n" to name)

    /** Ids of live sources whose NAME parses as a UUID: source lookups would take them for ids (R27). */
    fun sourceIdsWithUuidShapedNames(): List<String> = em.createQuery("select s from Source s where s.deleted = false", Source::class.java)
        .resultList.filter { runCatching { UUID.fromString(it.sourceName) }.isSuccess }.map { it.sourceId.toString() }

    private fun holders(role: RoleAuthority, field: String, value: String) = strings(
        "select distinct u.login from User u join u.roles r where r.authority.name = :a and r.$field = :v",
        "a" to role.authority, "v" to value,
    ).toSet()

    private fun strings(jpql: String, vararg params: Pair<String, Any>): List<String> =
        em.createQuery(jpql, String::class.java).also { q -> params.forEach { (k, v) -> q.setParameter(k, v) } }.resultList

    private fun uuids(jpql: String, vararg params: Pair<String, Any>): List<String> =
        em.createQuery(jpql, UUID::class.java).also { q -> params.forEach { (k, v) -> q.setParameter(k, v) } }.resultList.map { it.toString() }

    private companion object {
        val PERSONAL_AUTHORITIES = setOf(RoleAuthority.PARTICIPANT.authority, RoleAuthority.INACTIVE_PARTICIPANT.authority)
    }
}
