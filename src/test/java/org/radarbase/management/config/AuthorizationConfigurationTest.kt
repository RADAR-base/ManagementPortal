package org.radarbase.management.config

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.radarbase.auth.authorization.AuthorizationOracle
import org.radarbase.auth.authorization.EntityRelationService
import org.radarbase.auth.authorization.KetoAuthorizationOracle
import org.radarbase.auth.authorization.MPAuthorizationOracle
import org.radarbase.auth.authorization.ShadowAuthorizationOracle
import org.radarbase.management.ManagementPortalTestApp
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.junit.jupiter.SpringExtension

@ExtendWith(SpringExtension::class)
@SpringBootTest(classes = [ManagementPortalTestApp::class])
internal class AuthorizationConfigurationTest(
    @Autowired private val oracle: AuthorizationOracle,
) {
    private val relations = object : EntityRelationService {
        override suspend fun findOrganizationOfProject(project: String): String? = null
    }

    private fun create(backend: String, readUrl: String? = null) = createAuthorizationOracle(
        ManagementPortalProperties.Authorization(backend, ManagementPortalProperties.Keto(readUrl = readUrl)),
        relations,
    )

    @Test
    fun default_backend_is_token() {
        assertThat(oracle).isInstanceOf(MPAuthorizationOracle::class.java)
        assertThat(ManagementPortalProperties.Authorization().backend).isEqualTo("token")
    }

    @Test
    fun keto_backend_without_url_fails_startup() {
        assertThatThrownBy { create("keto") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { create("shadow", " ") }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun unknown_backend_fails_startup() {
        assertThatThrownBy { create("oops") }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun keto_and_shadow_backends_select_their_oracles() {
        assertThat(create("keto", "http://keto-read:4466")).isInstanceOf(KetoAuthorizationOracle::class.java)
        val shadow = create("SHADOW", "http://keto-read:4466")
        assertThat(shadow).isInstanceOf(ShadowAuthorizationOracle::class.java)
        (shadow as AutoCloseable).close()
        assertThat(create("token")).isInstanceOf(MPAuthorizationOracle::class.java)
    }
}
