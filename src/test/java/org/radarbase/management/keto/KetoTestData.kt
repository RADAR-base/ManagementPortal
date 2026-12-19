package org.radarbase.management.keto

import org.radarbase.auth.authorization.RoleAuthority
import org.radarbase.management.domain.Authority
import org.radarbase.management.domain.Organization
import org.radarbase.management.domain.Project
import org.radarbase.management.domain.Role
import org.radarbase.management.domain.Source
import org.radarbase.management.domain.Subject
import org.radarbase.management.domain.User
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import javax.persistence.EntityManager

/** Creates and changes MP entities through JPA, each call in its own committed transaction. */
class KetoTestData(private val em: EntityManager, private val tx: TransactionTemplate) {
    fun <T> commit(block: () -> T): T = tx.execute { block() }!!

    fun name(prefix: String) = "$prefix-${UUID.randomUUID().toString().take(8)}"

    fun org(name: String): Organization = commit {
        Organization().apply { this.name = name; description = "d"; location = "l" }.also(em::persist)
    }

    fun project(name: String, org: String? = null): Project = commit {
        Project().apply {
            projectName = name; description = "d"; location = "l"
            organization = org?.let { findOrg(it) }
        }.also(em::persist)
    }

    fun user(login: String): User = commit {
        User().apply { setLogin(login); password = "p".repeat(60); activated = true }.also(em::persist)
    }

    fun role(authority: RoleAuthority, project: String? = null, org: String? = null): Role =
        Role().apply {
            this.authority = em.find(Authority::class.java, authority.authority)
            this.project = project?.let { findProject(it) }
            this.organization = org?.let { findOrg(it) }
        }.also(em::persist)

    /** Gives [login] the role; creates the user when missing. */
    fun grant(login: String, authority: RoleAuthority, project: String? = null, org: String? = null) = commit {
        val user = em.createQuery("select u from User u where u.login = :l", User::class.java).setParameter("l", login).resultList
            .firstOrNull() ?: User().apply { setLogin(login); password = "p".repeat(60); activated = true }.also(em::persist)
        user.roles.add(role(authority, project, org))
    }

    fun revoke(login: String, authority: RoleAuthority, project: String? = null) = commit {
        findUser(login).roles.removeIf { it.authority?.name == authority.authority && it.project?.projectName == project }
    }

    /** A participant: a user with an active PARTICIPANT role in [project] and a Subject. */
    fun subject(login: String, project: String): Subject = commit {
        val user = User().apply { setLogin(login); password = "p".repeat(60); activated = true }.also(em::persist)
        user.roles.add(role(RoleAuthority.PARTICIPANT, project))
        Subject().apply { this.user = user }.also(em::persist)
    }

    /** Moves the subject: the old PARTICIPANT role becomes INACTIVE_PARTICIPANT, [to] becomes the active project. */
    fun moveSubject(login: String, to: String) = commit {
        val user = findUser(login)
        val old = user.roles.single { it.authority?.name == RoleAuthority.PARTICIPANT.authority }
        user.roles.remove(old)
        user.roles.add(role(RoleAuthority.INACTIVE_PARTICIPANT, old.project?.projectName))
        user.roles.add(role(RoleAuthority.PARTICIPANT, to))
    }

    fun deactivateSubject(login: String) = commit {
        val user = findUser(login)
        val old = user.roles.single { it.authority?.name == RoleAuthority.PARTICIPANT.authority }
        user.roles.remove(old)
        user.roles.add(role(RoleAuthority.INACTIVE_PARTICIPANT, old.project?.projectName))
        findSubject(login).removed = true
    }

    fun source(name: String, subject: String? = null, project: String? = null): Source = commit {
        Source().apply {
            sourceName = name
            sourceId = UUID.randomUUID()
            this.subject = subject?.let { findSubject(it) }
            this.project = project?.let { findProject(it) }
        }.also(em::persist)
    }

    fun assignSource(id: UUID, subject: String?) = commit { findSource(id).subject = subject?.let { findSubject(it) } }
    fun renameSource(id: UUID, name: String) = commit { findSource(id).sourceName = name }
    fun deleteSource(id: UUID) = commit { em.remove(findSource(id)) }
    fun renameProject(from: String, to: String) = commit { findProject(from).projectName = to }
    fun moveProject(name: String, org: String?) = commit { findProject(name).organization = org?.let { findOrg(it) } }
    fun renameOrg(from: String, to: String) = commit { findOrg(from).name = to }
    fun deleteOrg(name: String) = commit { em.remove(findOrg(name)) }
    fun deleteProject(name: String) = commit { em.remove(findProject(name)) }
    fun deleteUser(login: String) = commit { em.remove(findUser(login)) }
    fun deleteSubject(login: String) = commit { em.remove(findSubject(login)) }

    fun findOrg(name: String): Organization =
        em.createQuery("select o from Organization o where o.name = :n", Organization::class.java).setParameter("n", name).singleResult
    fun findProject(name: String): Project =
        em.createQuery("select p from Project p where p.projectName = :n", Project::class.java).setParameter("n", name).singleResult
    fun findUser(login: String): User =
        em.createQuery("select u from User u where u.login = :l", User::class.java).setParameter("l", login).singleResult
    fun findSubject(login: String): Subject =
        em.createQuery("select s from Subject s where s.user.login = :l", Subject::class.java).setParameter("l", login).singleResult
    fun findSource(id: UUID): Source =
        em.createQuery("select s from Source s where s.sourceId = :i", Source::class.java).setParameter("i", id).singleResult
}
