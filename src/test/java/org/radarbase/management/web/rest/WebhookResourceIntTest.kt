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
import org.radarbase.management.service.KratosAdminClient
import org.radarbase.management.security.KratosWebhookKeyFilter
import org.radarbase.management.service.ProjectService
import org.radarbase.management.service.dto.SubjectDTO
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.springframework.http.HttpHeaders
import java.util.concurrent.CopyOnWriteArrayList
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

    /** Kratos admin stub: identities it does not know, the ones deleted, and whether delete fails. */
    private val unknownIdentities = CopyOnWriteArrayList<String>()
    private val deletedIdentities = CopyOnWriteArrayList<String>()
    @Volatile private var deleteFails = false
    @Volatile private var lookupDelayMs = 0L

    private fun propertiesWithKey(key: String?) =
        properties.copy(identityServer = properties.identityServer.copy(webhookApiKey = key))

    private fun resource(users: UserService = userService, subjects: SubjectService = subjectService) = WebhookResource(
        subjects, projectService, users, userRepository, objectMapper, propertiesWithKey(KEY),
    ).also {
        it.sessionService = SessionService("http://127.0.0.1:${kratos.address.port}")
        it.kratosAdmin = KratosAdminClient("http://127.0.0.1:${kratos.address.port}")
    }

    private fun mockMvcFor(resource: WebhookResource) = MockMvcBuilders.standaloneSetup(resource)
        .addFilter<org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder>(
            KratosWebhookKeyFilter(KEY), KratosWebhookKeyFilter.URL_PATTERN)
        .setControllerAdvice(exceptionTranslator).build()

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
            createContext("/admin/identities/") { exchange ->
                val id = exchange.requestURI.path.substringAfterLast('/')
                if (lookupDelayMs > 0) Thread.sleep(lookupDelayMs)
                val code = when {
                    exchange.requestMethod == "DELETE" && deleteFails -> 500
                    exchange.requestMethod == "DELETE" -> { deletedIdentities += id; 204 }
                    id in unknownIdentities -> 404
                    else -> 200
                }
                exchange.sendResponseHeaders(code, -1)
                exchange.close()
            }
            start()
        }
        mockMvc = mockMvcFor(resource())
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
            if (key != null) header(HttpHeaders.AUTHORIZATION, key)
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
                .header(HttpHeaders.AUTHORIZATION, KEY)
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
    fun refuses_to_start_with_a_missing_placeholder_or_short_key() {
        val bad = listOf(null, "", "   ", "x", "k".repeat(31), "change-me-kratos-webhook-key", "Change-Me-" + "k".repeat(40),
            " " + "k".repeat(32), "k".repeat(32) + " ", "k".repeat(16) + " " + "k".repeat(16), "k".repeat(31) + "\u00e9")
        for (key in bad) {
            assertThatThrownBy { KratosWebhookKeyFilter(key) }
                .isInstanceOf(IllegalStateException::class.java)
                .hasMessageContaining("managementportal.identityServer.webhookApiKey")
        }
        KratosWebhookKeyFilter("k".repeat(32))
    }

    @Test
    fun validate_rejects_login_with_surrounding_whitespace() {
        val ongoing = project(ProjectStatus.ONGOING)
        for (login in listOf("padded ", " padded", "padded\t")) {
            hook("/subjects/validate", body(null, ongoing, login)).isKratosRefusal()
        }
    }

    @Test
    fun the_key_in_another_header_is_not_accepted() {
        perform(post("/api/webhook/kratos/subjects/validate").contentType(MediaType.APPLICATION_JSON)
            .header("X-Kratos-Webhook-Key", KEY).content(body(null, project(ProjectStatus.ONGOING), "x-login")))
            .andExpect(status().isUnauthorized)
    }

    // ---- removed subjects stay deactivated (R86) ----

    @Test
    fun activate_does_nothing_for_a_removed_subject() {
        existingSubject("gone-login", "gone-identity")
        subjectRepository.save(subjectRepository.findOneWithEagerBySubjectLogin("gone-login")!!.apply { removed = true })
        assertThat(userRepository.findOneByLogin("gone-login")!!.activated).isFalse()
        sessionIdentityJson = identityJson("gone-identity", "radar", "gone-login")
        TestTransaction.flagForCommit()
        TestTransaction.end()
        try {
            hook("/subjects/activate", body("gone-identity", "radar", "gone-login")).andExpect(status().isOk)
            assertThat(userRepository.findOneByLogin("gone-login")!!.activated).isFalse()
        } finally {
            TransactionTemplate(transactionManager).executeWithoutResult { subjectService.deleteSubject("gone-login") }
        }
    }

    // ---- identity link (R87) ----

    @Test
    fun staff_created_subjects_have_no_identity_and_an_identity_links_one_user() {
        val project = projectService.findOneByName(project(ProjectStatus.ONGOING))
        val staff = runBlocking {
            subjectService.createSubject(SubjectDTO().apply { login = "staff-made"; this.project = project; externalId = "some-kratos-id" })!!
        }
        assertThat(userRepository.findOneByLogin(staff.login!!)!!.identity).isNull()
        existingSubject("linked-a", "dup-identity")
        assertThatThrownBy {
            existingSubject("linked-b", "dup-identity")
            userRepository.flush()
        }.isInstanceOf(Exception::class.java)
    }

    // ---- create compensates, is idempotent and checks Kratos (R89, R92) ----

    @Test
    fun create_for_an_identity_unknown_to_kratos_is_refused() {
        unknownIdentities += "ghost-identity"
        val before = subjectCount()
        hook("/subjects", body("ghost-identity", project(ProjectStatus.ONGOING), "ghost-login")).isKratosRefusal()
        assertThat(subjectCount()).isEqualTo(before)
        assertThat(deletedIdentities).isEmpty()
    }

    /** The race: two identities got past validate with the same login; the second create must leave nothing behind. */
    @Test
    fun create_refused_after_validate_deletes_the_kratos_identity() {
        val ongoing = project(ProjectStatus.ONGOING)
        hook("/subjects", body("winner-identity", ongoing, "race-login")).andExpect(status().isCreated)
        val before = subjectCount()
        hook("/subjects", body("loser-identity", ongoing, "race-login")).isKratosRefusal()
        assertThat(deletedIdentities).containsExactly("loser-identity")
        assertThat(subjectCount()).isEqualTo(before)
        assertThat(subjectService.findOneByIdentity("winner-identity")!!.user!!.login).isEqualTo("race-login")
    }

    @Test
    fun create_refused_because_project_ended_deletes_the_kratos_identity() {
        hook("/subjects", body("late-identity", project(ProjectStatus.ENDED), "late-login")).isKratosRefusal()
        assertThat(deletedIdentities).containsExactly("late-identity")
    }

    @Test
    fun create_failing_after_the_subject_exists_removes_subject_and_identity() {
        existingSubject("probe-login", "probe-identity")
        val probe = userService.getUserWithAuthoritiesByLogin("probe-login")
        // the lookup after creation answers with the probe user, whose update then fails
        val failing = mock<UserService> {
            on { getUserWithAuthoritiesByLogin(any()) } doReturn probe
            onBlocking { updateUser(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull()) } doThrow RuntimeException("kratos down")
        }
        val before = subjectCount()
        val mvc = mockMvcFor(resource(failing))
        val ongoing = project(ProjectStatus.ONGOING)
        val result = mvc.perform(post("/api/webhook/kratos/subjects").contentType(MediaType.APPLICATION_JSON)
            .header(HttpHeaders.AUTHORIZATION, KEY).content(body("fail-identity", ongoing, "fail-login")))
        val mvcResult = result.andReturn()
        (if (mvcResult.request.isAsyncStarted) mvc.perform(asyncDispatch(mvcResult)) else result).isKratosRefusal()
        assertThat(deletedIdentities).containsExactly("fail-identity")
        assertThat(userRepository.findOneByLogin("fail-login")).isNull()
        assertThat(subjectCount()).isEqualTo(before)
    }

    @Test
    fun a_failed_subject_delete_keeps_the_identity_and_fails_the_call() {
        existingSubject("probe2-login", "probe2-identity")
        val probe = userService.getUserWithAuthoritiesByLogin("probe2-login")
        val failingUsers = mock<UserService> {
            on { getUserWithAuthoritiesByLogin(any()) } doReturn probe
            onBlocking { updateUser(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull()) } doThrow RuntimeException("kratos down")
        }
        val failingSubjects = mock<SubjectService> {
            onBlocking { createSubject(any<String>(), any<ProjectDTO>(), any<String>(), any<Map<String, String>>()) } doReturn
                SubjectDTO().apply { login = "keep-login" }
            on { deleteSubject(any()) } doThrow RuntimeException("db down")
        }
        val ongoing = project(ProjectStatus.ONGOING)
        val result = runCatching {
            runBlocking { resource(failingUsers, failingSubjects).createSubject(body("keep-identity", ongoing, "keep-login")) }
        }
        assertThat(result.isFailure).isTrue()
        assertThat(deletedIdentities).isEmpty()
    }

    @Test
    fun a_slow_kratos_admin_is_cut_off_after_three_seconds() {
        lookupDelayMs = 8000
        val started = System.nanoTime()
        val result = runCatching {
            runBlocking { resource().createSubject(body("slow-identity", project(ProjectStatus.ONGOING), "slow-login")) }
        }
        assertThat(result.isFailure).isTrue()
        assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(5000)
    }

    @Test
    fun the_key_filter_covers_every_path_that_spring_security_ignores() {
        assertThat(KratosWebhookKeyFilter.URL_PATTERN).isEqualTo("/api/webhook/*")
    }

    @Test
    fun create_is_idempotent_for_a_kratos_retry() {
        val ongoing = project(ProjectStatus.ONGOING)
        hook("/subjects", body("retry-identity", ongoing, "retry-login")).andExpect(status().isCreated)
        val before = subjectCount()
        hook("/subjects", body("retry-identity", ongoing, "Retry-Login")).andExpect(status().isCreated)
        assertThat(subjectCount()).isEqualTo(before)
        assertThat(deletedIdentities).isEmpty()
    }

    @Test
    fun create_raises_when_the_identity_cannot_be_deleted() {
        deleteFails = true
        val result = mockMvc.perform(post("/api/webhook/kratos/subjects").contentType(MediaType.APPLICATION_JSON)
            .header(HttpHeaders.AUTHORIZATION, KEY).content(body("stuck-identity", project(ProjectStatus.ENDED), "stuck-login")))
        val mvcResult = result.andReturn()
        val answer = if (mvcResult.request.isAsyncStarted) mockMvc.perform(asyncDispatch(mvcResult)) else result
        answer.andExpect(status().is5xxServerError)
    }

    companion object {
        private const val KEY = "test-webhook-key-0123456789-abcdefghij"
    }
}
