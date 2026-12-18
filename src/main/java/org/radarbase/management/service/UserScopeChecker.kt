package org.radarbase.management.service

import org.radarbase.auth.authorization.Permission
import org.radarbase.auth.authorization.RoleAuthority
import org.radarbase.management.domain.Role
import org.radarbase.management.domain.User
import org.radarbase.management.repository.OrganizationRepository
import org.radarbase.management.repository.ProjectRepository
import org.radarbase.management.repository.UserRepository
import org.radarbase.management.security.NotAuthorizedException
import org.radarbase.management.service.dto.RoleDTO
import org.radarbase.management.web.rest.errors.BadRequestException
import org.radarbase.management.web.rest.errors.EntityName
import org.radarbase.management.web.rest.errors.ErrorConstants
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

/**
 * Authorizes USER_* permissions against the project or organization a role (or an existing user's roles)
 * puts the user in, so a project admin can no longer manage users of other projects.
 */
@Component
@Transactional(readOnly = true)
class UserScopeChecker(
    private val authService: AuthService,
    private val userRepository: UserRepository,
    private val projectRepository: ProjectRepository,
    private val organizationRepository: OrganizationRepository,
) {
    /** The project (with its organization) or organization a role covers; both null is the global scope. */
    private data class Scope(val project: String? = null, val organization: String? = null)

    /** Creating a user with [roleDtos]: [permission] must pass in EACH role's scope; no roles means global scope. */
    fun checkAssignment(permission: Permission, roleDtos: Set<RoleDTO>?) {
        scopesOf(roleDtos).ifEmpty { listOf(Scope()) }.forEach { check(permission, it) }
    }

    /**
     * Reading, updating or deleting the user with [login] (loaded from the database): the caller is that
     * user, or passes in any scope the target holds roles in. A target with a global role or no roles, or
     * an unknown login, needs a global-scoped caller.
     */
    fun checkTarget(permission: Permission, login: String?) {
        checkTarget(permission, login?.let { userRepository.findOneWithRolesByLogin(it) }, login)
    }

    /**
     * Updating the user with [id] to hold [newRoles]: the target rule on the stored user (by id, not by the
     * body's login) AND [permission] in each added and each removed role's scope.
     */
    fun checkUpdate(permission: Permission, id: Long?, newRoles: Set<RoleDTO>?) =
        checkUpdate(permission, id?.let { userRepository.findById(it).orElse(null) }, newRoles)

    /** As [checkUpdate], for the stored user with [login] (the roles endpoint). */
    fun checkUpdateByLogin(permission: Permission, login: String?, newRoles: Set<RoleDTO>?) =
        checkUpdate(permission, login?.let { userRepository.findOneWithRolesByLogin(it) }, newRoles)

    private fun checkUpdate(permission: Permission, target: User?, newRoles: Set<RoleDTO>?) {
        checkTarget(permission, target, target?.login)
        val newKeys = newRoles.orEmpty().map { Triple(it.authorityName, it.projectId, it.organizationId) }.toSet()
        val current = target?.roles.orEmpty()
        val removed = current.filter { Triple(it.authority?.name, it.project?.id, it.organization?.id) !in newKeys }
        (scopesOf(newRoles) + removed.map { scopeOf(it) }).distinct().forEach { check(permission, it) }
    }

    private fun checkTarget(permission: Permission, target: User?, login: String?) {
        if (authService.isCurrentUser(login) && passes { authService.checkPermission(permission, { it.user(login) }) }) {
            return
        }
        val scopes = target?.roles.orEmpty().map { scopeOf(it) }.distinct()
        val candidates = if (scopes.isEmpty() || Scope() in scopes) listOf(Scope()) else scopes
        if (candidates.none { passes { check(permission, it) } }) {
            throw denied()
        }
    }

    private fun denied() = NotAuthorizedException(DENIED)

    private fun passes(block: () -> Unit): Boolean = try {
        block()
        true
    } catch (ex: NotAuthorizedException) {
        false
    }

    private fun check(permission: Permission, scope: Scope) {
        val entity = when {
            scope.project != null -> Permission.Entity.PROJECT
            scope.organization != null -> Permission.Entity.ORGANIZATION
            else -> permission.entity
        }
        try {
            authService.checkPermission(permission, { it.project(scope.project).organization(scope.organization) }, entity)
        } catch (ex: NotAuthorizedException) {
            // the default text names the caller and the project or organization
            throw denied()
        }
    }

    private fun scopeOf(role: Role): Scope = when (role.role?.scope) {
        RoleAuthority.Scope.ORGANIZATION -> Scope(organization = role.organization?.name)
        RoleAuthority.Scope.PROJECT -> Scope(project = role.project?.projectName, organization = role.project?.organizationName)
        else -> Scope()
    }

    private fun scopesOf(roleDtos: Set<RoleDTO>?): List<Scope> = roleDtos.orEmpty().map { dto ->
        when (RoleService.getRoleAuthority(dto).scope) {
            RoleAuthority.Scope.GLOBAL -> Scope()
            RoleAuthority.Scope.ORGANIZATION -> Scope(
                organization = organizationRepository.findById(malformed(dto.organizationId)).orElseThrow { denied() }.name
            )
            RoleAuthority.Scope.PROJECT -> projectRepository.findByIdWithOrganization(malformed(dto.projectId))
                ?.let { Scope(it.projectName, it.organizationName) } ?: throw denied() // unknown id looks like a denied one
        }
    }.distinct()

    private fun malformed(id: Long?): Long = id ?: throw BadRequestException(
        "A role needs the id of its project or organization", EntityName.USER, ErrorConstants.ERR_VALIDATION,
    )

    private companion object {
        const val DENIED = "Not authorized to access this user."
    }
}
