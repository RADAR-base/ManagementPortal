package org.radarbase.management.service

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.radarbase.auth.authorization.EntityRelationService
import org.radarbase.auth.authorization.MPAuthorizationOracle
import org.radarbase.auth.authorization.Permission
import org.radarbase.auth.token.RadarToken
import org.radarbase.management.security.NotAuthorizedException
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder

/** 403 texts reach the caller, so they must not carry the caller's names or the entity acted on. */
internal class AuthServiceDenialTextTest {
    private val token = mock(RadarToken::class.java).also {
        `when`(it.username).thenReturn("secret-user")
        `when`(it.clientId).thenReturn("secret-client")
        `when`(it.subject).thenReturn("subject-id")
        `when`(it.roles).thenReturn(emptySet())
        `when`(it.scopes).thenReturn(emptySet())
    }
    private val service = AuthService(
        MPAuthorizationOracle(object : EntityRelationService {
            override suspend fun findOrganizationOfProject(project: String): String? = null
        }),
    )

    @AfterEach
    fun clear() = SecurityContextHolder.clearContext()

    @Test
    fun denial_messages_are_generic() {
        SecurityContextHolder.getContext().authentication = TestingAuthenticationToken("p", token)
        val scope = catch { service.checkScope(Permission.SOURCE_READ) }
        val entity = catch {
            service.checkPermission(Permission.SOURCE_READ, { it.project("secret-project").source("secret-source") })
        }
        listOf(scope, entity).forEach {
            assertThat(it).contains("SOURCE_READ")
                .doesNotContain("secret-user", "secret-client", "secret-project", "secret-source")
        }
    }

    private fun catch(block: () -> Unit): String =
        assertThatThrownBy(block).isInstanceOf(NotAuthorizedException::class.java).actual().message!!
}
