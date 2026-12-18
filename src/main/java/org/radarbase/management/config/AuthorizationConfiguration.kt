package org.radarbase.management.config

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.radarbase.auth.authorization.AuthorizationBackend
import org.radarbase.auth.authorization.AuthorizationOracle
import org.radarbase.auth.authorization.AuthorizationOracles
import org.radarbase.auth.authorization.EntityRelationService
import org.radarbase.management.repository.ProjectRepository
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration
class AuthorizationConfiguration(
    private val projectRepository: ProjectRepository,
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
