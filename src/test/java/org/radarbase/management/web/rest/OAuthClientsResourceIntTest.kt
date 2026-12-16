package org.radarbase.management.web.rest

import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.radarbase.auth.authentication.OAuthHelper
import org.radarbase.management.ManagementPortalTestApp
import org.radarbase.management.domain.Authority
import org.radarbase.management.domain.Role
import org.radarbase.management.domain.User
import org.radarbase.management.domain.enumeration.ProjectStatus
import org.radarbase.management.repository.MetaTokenRepository
import org.radarbase.management.repository.ProjectRepository
import org.radarbase.management.service.ProjectService
import org.radarbase.management.service.SubjectService
import org.radarbase.management.service.dto.ProjectDTO
import org.radarbase.management.web.rest.errors.ExceptionTranslator
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.mock.web.MockFilterConfig
import org.springframework.test.context.junit.jupiter.SpringExtension
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.RequestPostProcessor
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder
import org.springframework.transaction.annotation.Transactional

/** Pairing (meta-token creation): a participant pairing themselves is self-enrolment (R45). */
@ExtendWith(SpringExtension::class)
@SpringBootTest(classes = [ManagementPortalTestApp::class])
@Transactional
internal class OAuthClientsResourceIntTest(
    @Autowired private val oAuthClientsResource: OAuthClientsResource,
    @Autowired private val subjectService: SubjectService,
    @Autowired private val projectService: ProjectService,
    @Autowired private val projectRepository: ProjectRepository,
    @Autowired private val metaTokenRepository: MetaTokenRepository,
    @Autowired private val exceptionTranslator: ExceptionTranslator,
) {
    private fun mockMvc(user: User, token: RequestPostProcessor): MockMvc {
        val filter = OAuthHelper.createAuthenticationFilter(user)
        filter.init(MockFilterConfig())
        return MockMvcBuilders.standaloneSetup(oAuthClientsResource).setControllerAdvice(exceptionTranslator)
            .addFilter<StandaloneMockMvcBuilder>(filter)
            .defaultRequest<StandaloneMockMvcBuilder>(get("/").with(token))
            .build()
    }

    /** A subject in a new project with [status], and a MockMvc authenticated as that subject. */
    private fun participant(status: ProjectStatus): Pair<String, MockMvc> {
        val projectName = "pair-${status.name.lowercase()}"
        val login = "pair-participant-${status.name.lowercase()}"
        val project = projectService.save(ProjectDTO().apply {
            this.projectName = projectName
            description = "d"
            location = "l"
            projectStatus = status
        })
        runBlocking { subjectService.createSubject(login, project, "identity-$login") }
        val user = User().apply {
            setLogin(login)
            activated = true
            roles = mutableSetOf(
                Role(Authority("ROLE_PARTICIPANT"), projectRepository.findOneWithEagerRelationshipsByName(projectName))
            )
        }
        return login to mockMvc(user, OAuthHelper.bearerToken(login, "$projectName:ROLE_PARTICIPANT"))
    }

    private fun pair(mockMvc: MockMvc, login: String) =
        mockMvc.perform(get("/api/oauth-clients/pair").param("login", login).param("clientId", "pRMT"))

    @Test
    fun participant_cannot_pair_self_when_project_does_not_accept_enrolment() {
        for (status in ProjectStatus.values().filter { it != ProjectStatus.ONGOING }) {
            val (login, mockMvc) = participant(status)
            val before = metaTokenRepository.count()
            pair(mockMvc, login).andExpect(status().isForbidden)
            assertThat(metaTokenRepository.count()).isEqualTo(before)
        }
    }

    @Test
    fun participant_can_pair_self_in_ongoing_project() {
        val (login, mockMvc) = participant(ProjectStatus.ONGOING)
        pair(mockMvc, login).andExpect(status().isOk)
    }

    @Test
    fun staff_can_pair_subject_in_any_status() {
        val admin = mockMvc(OAuthHelper.createAdminUser(), OAuthHelper.bearerToken())
        for (status in ProjectStatus.values()) {
            val (login, _) = participant(status)
            pair(admin, login).andExpect(status().isOk)
        }
    }
}
