package org.radarbase.management.config

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.radarbase.auth.authorization.AuthorizationBackend
import org.radarbase.auth.authorization.AuthorizationOracle
import org.radarbase.auth.authorization.AuthorizationOracles
import org.radarbase.auth.authorization.EntityRelationService
import org.radarbase.management.repository.OrganizationRepository
import org.radarbase.management.repository.ProjectRepository
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration
class AuthorizationConfiguration(
    private val projectRepository: ProjectRepository,
    private val organizationRepository: OrganizationRepository,
    private val properties: ManagementPortalProperties,
) {
    // A shadow oracle is AutoCloseable; Spring infers its close() as the destroy method.
    @Bean
    fun authorizationOracle(): AuthorizationOracle = createAuthorizationOracle(
        properties.authorization,
        object : EntityRelationService {
            override suspend fun findOrganizationOfProject(project: String): String? = withContext(Dispatchers.IO) {
                projectRepository.findOneWithEagerRelationshipsByName(project)?.organizationName
            }

            // shortcut: lists every name per referents call; page or cache once installs outgrow a few thousand projects
            override suspend fun projectNames(): Collection<String> = withContext(Dispatchers.IO) {
                projectRepository.findAllProjectNames()
            }

            override suspend fun organizationNames(): Collection<String> = withContext(Dispatchers.IO) {
                organizationRepository.findAllNames()
            }
        },
    )
}

/** The oracle selected by `managementportal.authorization.backend`; shadow and keto need `keto.readUrl`. */
internal fun createAuthorizationOracle(
    authorization: ManagementPortalProperties.Authorization,
    relations: EntityRelationService,
): AuthorizationOracle {
    val backend = try {
        AuthorizationBackend.valueOf(authorization.backend.trim().uppercase())
    } catch (ex: IllegalArgumentException) {
        throw IllegalArgumentException("managementportal.authorization.backend must be token, shadow or keto", ex)
    }
    return AuthorizationOracles.create(backend, relations, authorization.keto.readUrl)
}
