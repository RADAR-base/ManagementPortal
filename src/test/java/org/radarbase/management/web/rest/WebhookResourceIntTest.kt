package org.radarbase.management.web.rest

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.radarbase.auth.kratos.SessionService
import org.radarbase.management.ManagementPortalTestApp
import org.radarbase.management.config.ManagementPortalProperties
import org.radarbase.management.domain.enumeration.ProjectStatus
import org.radarbase.management.repository.ProjectRepository
import org.radarbase.management.repository.SubjectRepository
import org.radarbase.management.repository.UserRepository
import org.radarbase.management.service.ProjectService
import org.radarbase.management.service.SubjectService
import org.radarbase.management.service.UserService
import org.radarbase.management.service.dto.ProjectDTO
import org.radarbase.management.web.rest.errors.ExceptionTranslator
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.test.context.junit.jupiter.SpringExtension
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.RequestBuilder
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.test.context.transaction.TestTransaction
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.net.InetSocketAddress

/** Kratos webhooks: shared-secret header, enrolment gate (spec §8.3, §8.5) and binding by Kratos identity. */
@ExtendWith(SpringExtension::class)
@SpringBootTest(classes = [ManagementPortalTestApp::class])
@Transactional
internal class WebhookResourceIntTest(
    @Autowired private val subjectService: SubjectService,
    @Autowired private val subjectRepository: SubjectRepository,
    @Autowired private val projectService: ProjectService,
    @Autowired private val projectRepository: ProjectRepository,
    @Autowired private val userService: UserService,
    @Autowired private val userRepository: UserRepository,
    @Autowired private val objectMapper: ObjectMapper,
    @Autowired private val properties: ManagementPortalProperties,
    @Autowired private val exceptionTranslator: ExceptionTranslator,
    @Autowired private val transactionManager: PlatformTransactionManager,
) {
    private lateinit var mockMvc: MockMvc
    private lateinit var kratos: HttpServer

    /** Identity that the stub Kratos `/sessions/whoami` reports for any cookie. */
    @Volatile private var sessionIdentityJson = "{}"

    private fun propertiesWithKey(key: String?) =
        properties.copy(identityServer = properties.identityServer.copy(webhookApiKey = key))

    private fun resource(key: String? = KEY) = WebhookResource(
        subjectService, projectService, userService, userRepository, objectMapper, propertiesWithKey(key),
    )

    @BeforeEach
    fun setUp() {
        kratos = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/sessions/whoami") { exchange ->
                if (exchange.requestHeaders.getFirst("Cookie").orEmpty().contains("expired")) {
                    exchange.sendResponseHeaders(401, -1)
                    exchange.close()
                    return@createContext
                }
                val body = """{"id":"s","active":true,"expires_at":"2030-01-01T00:00:00Z",
                    |"authenticated_at":"2026-01-01T00:00:00Z","authenticator_assurance_level":"aal1",
                    |"authentication_methods":[],"issued_at":"2026-01-01T00:00:00Z","devices":[],
                    |"identity":$sessionIdentityJson}""".trimMargin().toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }
        val resource = resource()
        resource.sessionService = SessionService("http://127.0.0.1:${kratos.address.port}")
        mockMvc = MockMvcBuilders.standaloneSetup(resource).setControllerAdvice(exceptionTranslator).build()
    }

    @AfterEach
    fun stopKratos() = kratos.stop(0)

    private fun perform(request: RequestBuilder): ResultActions {
        val result = mockMvc.perform(request)
        val mvcResult = result.andReturn()
        return if (mvcResult.request.isAsyncStarted) mockMvc.perform(asyncDispatch(mvcResult)) else result
    }

    private fun hook(path: String, body: String, key: String? = KEY) = perform(
        post("/api/webhook/kratos$path").contentType(MediaType.APPLICATION_JSON).content(body).apply {
            if (key != null) header(WebhookResource.WEBHOOK_KEY_HEADER, key)
        }
    )

    private fun identityJson(id: String?, project: String, userId: String, schema: String = "subject") =
        """{${if (id != null) "\"id\":\"$id\"," else ""}"schema_id":"$schema",
           |"traits":{"email":"p@example.com","projects":[{"id":"$project","userId":"$userId"}]}}""".trimMargin()

    private fun body(id: String?, project: String, userId: String, schema: String = "subject") =
        """{"identity":${identityJson(id, project, userId, schema)},"cookies":{"ory_kratos_session":"tok"}}"""

    /** A project in [status], created on first use within the test transaction. */
    private fun project(status: ProjectStatus): String {
        val name = "webhook-${status.name.lowercase()}"
        if (projectRepository.findOneWithEagerRelationshipsByName(name) == null) {
            projectService.save(ProjectDTO().apply {
                projectName = name
                description = "d"
                location = "l"
                projectStatus = status
            })
        }
        return name
    }

    private fun existingSubject(login: String, identity: String, project: String = project(ProjectStatus.ONGOING)) =
        runBlocking { subjectService.createSubject(login, projectService.findOneByName(project), identity)!! }

    private fun subjectCount() = subjectRepository.count()

    private fun ResultActions.isKratosRefusal() = andExpect(status().isBadRequest)
        .andExpect(jsonPath("$.messages[0].instance_ptr").value("#/traits/projects"))
        .andExpect(jsonPath("$.messages[0].messages[0].id").value(4000001))
        .andExpect(jsonPath("$.messages[0].messages[0].type").value("error"))

    // ---- validate (Kratos response.parse: true, before the identity is stored) ----

    @Test
    fun validate_rejects_project_not_ongoing() {
        for (status in ProjectStatus.values().filter { it != ProjectStatus.ONGOING }) {
            hook("/subjects/validate", body(null, project(status), "new-login-${status.name.lowercase()}"))
                .isKratosRefusal()
        }
    }

    @Test
    fun validate_rejects_unknown_project() {
        hook("/subjects/validate", body(null, "no-such-project", "new-login")).isKratosRefusal()
    }

    @Test
    fun validate_rejects_existing_login() {
        existingSubject("victim-login", "victim-identity")
        val ongoing = project(ProjectStatus.ONGOING)
        hook("/subjects/validate", body(null, ongoing, "victim-login")).isKratosRefusal()
        hook("/subjects/validate", body(null, ongoing, "Victim-Login")).isKratosRefusal()
        hook("/subjects/validate", body(null, ongoing, "admin")).isKratosRefusal()
    }

    /** A login MP cannot store would let Kratos keep an identity whose subject creation then fails. */
    @Test
    fun validate_rejects_login_mp_cannot_store() {
        val ongoing = project(ProjectStatus.ONGOING)
        for (login in listOf("slash/login", "semi;colon", "x".repeat(51))) {
            hook("/subjects/validate", body(null, ongoing, login)).isKratosRefusal()
        }
    }

    @Test
    fun validate_rejects_non_subject_schema() {
        hook("/subjects/validate", body(null, project(ProjectStatus.ONGOING), "new-login", schema = "admin"))
            .isKratosRefusal()
    }

    @Test
    fun validate_accepts_ongoing_project() {
        val before = subjectCount()
        hook("/subjects/validate", body(null, project(ProjectStatus.ONGOING), "new-login"))
            .andExpect(status().isOk)
            .andExpect(content().string("{}"))
        assertThat(subjectCount()).isEqualTo(before)
    }

    // ---- create (after the identity is stored) ----

    @Test
    fun create_subject_rejects_project_not_ongoing() {
        val before = subjectCount()
        hook("/subjects", body("identity-ended", project(ProjectStatus.ENDED), "new-login")).isKratosRefusal()
        assertThat(subjectCount()).isEqualTo(before)
        assertThat(userRepository.findOneByLogin("new-login")).isNull()
    }

    @Test
    fun create_subject_rejects_existing_login_and_leaves_it_untouched() {
        val victim = existingSubject("victim-login", "victim-identity")
        val before = subjectCount()
        hook("/subjects", body("attacker-identity", project(ProjectStatus.ONGOING), "victim-login")).isKratosRefusal()
        assertThat(subjectCount()).isEqualTo(before)
        val stored = subjectRepository.findOneWithEagerBySubjectLogin("victim-login")!!
        assertThat(stored.user!!.identity).isEqualTo("victim-identity")
        assertThat(stored.activeProject!!.projectName).isEqualTo(victim.project!!.projectName)
    }

    @Test
    fun create_subject_rejects_identity_already_linked() {
        existingSubject("first-login", "shared-identity")
        val before = subjectCount()
        hook("/subjects", body("shared-identity", project(ProjectStatus.ONGOING), "second-login")).isKratosRefusal()
        assertThat(subjectCount()).isEqualTo(before)
    }

    @Test
    fun create_subject_in_ongoing_project_links_identity() {
        val ongoing = project(ProjectStatus.ONGOING)
        perform(
            post("/api/webhook/kratos/subjects").contentType(MediaType.APPLICATION_JSON)
                .header(WebhookResource.WEBHOOK_KEY_HEADER, KEY)
                .content(body("new-identity", ongoing, "new-login"))
        ).andExpect(status().isCreated)
        val subject = subjectService.findOneByIdentity("new-identity")!!
        assertThat(subject.user!!.login).isEqualTo("new-login")
        assertThat(subject.user!!.activated).isFalse()
        assertThat(subject.activeProject!!.projectName).isEqualTo(ongoing)
    }

    // ---- activate (verification after hook) ----

    /**
     * The Kratos session lookup resumes the handler on another thread, outside the test transaction,
     * so this test commits its fixtures and removes them afterwards.
     */
    @Test
    fun activate_uses_identity_not_traits() {
        existingSubject("s1-login", "identity-1", "radar")
        existingSubject("s2-login", "identity-2", "radar")
        TestTransaction.flagForCommit()
        TestTransaction.end()
        try {
            sessionIdentityJson = identityJson("identity-1", "radar", "s2-login")
            hook("/subjects/activate", body("identity-1", "radar", "s2-login"))
                .andExpect(status().isOk)
            assertThat(userRepository.findOneByLogin("s1-login")!!.activated).isTrue()
            assertThat(userRepository.findOneByLogin("s2-login")!!.activated).isFalse()
        } finally {
            TransactionTemplate(transactionManager).executeWithoutResult {
                subjectService.deleteSubject("s1-login")
                subjectService.deleteSubject("s2-login")
            }
        }
    }

    @Test
    fun activate_unknown_identity_is_404() {
        val before = subjectCount()
        sessionIdentityJson = identityJson("unknown-identity", project(ProjectStatus.ONGOING), "unknown-login")
        hook("/subjects/activate", body("unknown-identity", "x", "unknown-login"))
            .andExpect(status().isNotFound)
        assertThat(subjectCount()).isEqualTo(before)
        assertThat(userRepository.findOneByLogin("unknown-login")).isNull()
    }

    @Test
    fun activate_with_an_invalid_session_is_403() {
        existingSubject("inactive-login", "inactive-identity")
        val body = """{"identity":${identityJson("inactive-identity", "radar", "inactive-login")},
            |"cookies":{"ory_kratos_session":"expired"}}""".trimMargin()
        hook("/subjects/activate", body).andExpect(status().isForbidden)
        assertThat(userRepository.findOneByLogin("inactive-login")!!.activated).isFalse()
    }

    // ---- shared-secret header (R69) ----

    @Test
    fun every_endpoint_requires_the_webhook_key() {
        val ongoing = project(ProjectStatus.ONGOING)
        existingSubject("inactive-login", "inactive-identity")
        sessionIdentityJson = identityJson("inactive-identity", ongoing, "inactive-login")
        val before = subjectCount()
        for (path in listOf("/subjects/validate", "/subjects", "/subjects/activate")) {
            for (key in listOf(null, "", "wrong", KEY.dropLast(1) + "X", KEY + "X", KEY.uppercase())) {
                hook(path, body("inactive-identity-$path", ongoing, "fresh-login"), key)
                    .andExpect(status().isUnauthorized)
                    .andExpect(content().string(""))
            }
            // malformed body without a key is still 401, not 400
            hook(path, "{not json", null).andExpect(status().isUnauthorized)
        }
        hook("/subjects/activate", body("inactive-identity", ongoing, "inactive-login"), "wrong")
            .andExpect(status().isUnauthorized)
        assertThat(subjectCount()).isEqualTo(before)
        assertThat(userRepository.findOneByLogin("fresh-login")).isNull()
        assertThat(userRepository.findOneByLogin("inactive-login")!!.activated).isFalse()
    }

    @Test
    fun refuses_to_start_without_a_webhook_key() {
        for (key in listOf(null, "", "   ")) {
            assertThatThrownBy { resource(key) }
                .isInstanceOf(IllegalStateException::class.java)
                .hasMessageContaining("managementportal.identityServer.webhookApiKey")
        }
    }

    companion object {
        private const val KEY = "test-webhook-key-0123456789"
    }
}
