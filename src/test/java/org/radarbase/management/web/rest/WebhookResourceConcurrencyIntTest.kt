package org.radarbase.management.web.rest

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.radarbase.management.ManagementPortalTestApp
import org.radarbase.management.config.ManagementPortalProperties
import org.radarbase.management.domain.enumeration.ProjectStatus
import org.radarbase.management.repository.UserRepository
import org.radarbase.management.service.KratosAdminClient
import org.radarbase.management.service.ProjectService
import org.radarbase.management.service.SubjectService
import org.radarbase.management.service.UserService
import org.radarbase.management.service.dto.ProjectDTO
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.test.context.junit.jupiter.SpringExtension
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Not @Transactional: two real threads need committed rows to race on (N1). */
@ExtendWith(SpringExtension::class)
@SpringBootTest(classes = [ManagementPortalTestApp::class])
internal class WebhookResourceConcurrencyIntTest(
    @Autowired private val subjectService: SubjectService,
    @Autowired private val projectService: ProjectService,
    @Autowired private val userService: UserService,
    @Autowired private val userRepository: UserRepository,
    @Autowired private val objectMapper: ObjectMapper,
    @Autowired private val properties: ManagementPortalProperties,
) {
    private lateinit var kratos: HttpServer
    private val deleted = CopyOnWriteArrayList<String>()
    private val bothLookedUp = CountDownLatch(2)

    @BeforeEach
    fun setUp() {
        kratos = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/admin/identities/") { exchange ->
                if (exchange.requestMethod == "DELETE") {
                    deleted += exchange.requestURI.path.substringAfterLast('/')
                } else {
                    // hold both calls here so each has passed the idempotency lookup before either creates
                    bothLookedUp.countDown()
                    bothLookedUp.await(10, TimeUnit.SECONDS)
                }
                exchange.sendResponseHeaders(if (exchange.requestMethod == "DELETE") 204 else 200, -1)
                exchange.close()
            }
            executor = Executors.newCachedThreadPool() // the default single thread would serialise the two calls
            start()
        }
    }

    @AfterEach
    fun tearDown() {
        kratos.stop(0)
        userRepository.findOneByLogin("race-same")?.let { subjectService.deleteSubject(it.login) }
        runCatching { projectService.delete(projectService.findOneByName("concurrent-project").id!!) }
    }

    @Test
    fun concurrent_creates_for_one_identity_never_delete_the_winners_identity() {
        projectService.save(ProjectDTO().apply {
            projectName = "concurrent-project"; description = "d"; location = "l"; projectStatus = ProjectStatus.ONGOING
        })
        val body = """{"identity":{"id":"same-identity","schema_id":"subject","traits":{"email":"p@example.com",
            |"projects":[{"id":"concurrent-project","userId":"race-same"}]}}}""".trimMargin()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val calls = List(2) {
                pool.submit<ResponseEntity<Any>> {
                    val resource = WebhookResource(subjectService, projectService, userService, userRepository, objectMapper, properties)
                    resource.kratosAdmin = KratosAdminClient("http://127.0.0.1:${kratos.address.port}")
                    runBlocking { resource.createSubject(body) }
                }
            }
            val statuses = calls.map { it.get(30, TimeUnit.SECONDS).statusCode }
            assertThat(statuses).containsOnly(HttpStatus.CREATED)
            assertThat(deleted).isEmpty()
            assertThat(userRepository.findOneByIdentity("same-identity")!!.login).isEqualTo("race-same")
        } finally {
            pool.shutdownNow()
        }
    }
}
