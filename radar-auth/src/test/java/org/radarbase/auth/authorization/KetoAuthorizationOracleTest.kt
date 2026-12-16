package org.radarbase.auth.authorization

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.Timeout
import org.radarbase.auth.keto.KetoContainer
import org.radarbase.auth.keto.KetoReadClient
import org.radarbase.auth.keto.KetoTupleProjector
import org.radarbase.auth.keto.KetoWriteClient
import org.radarbase.auth.keto.OrganizationFacts
import org.radarbase.auth.keto.PlatformFacts
import org.radarbase.auth.keto.ProjectFacts
import org.radarbase.auth.keto.SourceFacts
import org.radarbase.auth.keto.SubjectFacts
import org.radarbase.auth.keto.UserFacts
import org.radarbase.auth.token.DataRadarToken
import org.radarbase.auth.token.RadarToken
import org.testcontainers.DockerClientFactory
import java.net.InetSocketAddress
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** [KetoAuthorizationOracle] against real Keto (Testcontainers) loaded with projector tuples. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(value = 120, unit = TimeUnit.SECONDS)
internal class KetoAuthorizationOracleTest {
    private lateinit var keto: KetoContainer
    private lateinit var oracle: KetoAuthorizationOracle

    private val relations = object : EntityRelationService {
        override suspend fun findOrganizationOfProject(project: String): String? = mapOf("projA" to "orgA", "projB" to "orgB")[project]
    }

    private val srcA = "3f2b6c1e-8a4d-4e0b-9c7a-1d2e3f4a5b6c"

    @BeforeAll
    fun start() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable, "Docker unavailable")
        keto = KetoContainer().also { it.start() }
        val tuples = KetoTupleProjector.tuples(PlatformFacts(setOf("root"))) +
            KetoTupleProjector.tuples(OrganizationFacts("orgA", setOf("orgAdmA"), setOf("projA"))) +
            KetoTupleProjector.tuples(OrganizationFacts("orgB", emptySet(), setOf("projB"))) +
            KetoTupleProjector.tuples(ProjectFacts("projA", "orgA", setOf("admA", "admA2"), emptySet(), emptySet(), emptySet())) +
            KetoTupleProjector.tuples(ProjectFacts("projB", "orgB", setOf("admB"), emptySet(), emptySet(), emptySet())) +
            KetoTupleProjector.tuples(ProjectFacts("projLegacy", null, emptySet(), emptySet(), emptySet(), emptySet())) +
            KetoTupleProjector.tuples(SubjectFacts("partA", setOf("projA"), "projA")) +
            KetoTupleProjector.tuples(SubjectFacts("partA2", setOf("projA"), "projA")) +
            KetoTupleProjector.tuples(SubjectFacts("partB", setOf("projB"), "projB")) +
            KetoTupleProjector.tuples(SourceFacts(srcA, "phone-A", "partA", "projA")) +
            KetoTupleProjector.tuples(UserFacts("orgAdmA", setOf("orgA"), emptySet())) +
            KetoTupleProjector.tuples(UserFacts("admA", emptySet(), setOf("projA"))) +
            KetoTupleProjector.tuples(UserFacts("admA2", emptySet(), setOf("projA"))) +
            KetoTupleProjector.tuples(UserFacts("admB", emptySet(), setOf("projB")))
        runBlocking { KetoWriteClient(keto.writeUrl).patch(tuples, emptySet()) }
        oracle = KetoAuthorizationOracle(KetoReadClient(keto.readUrl), relations)
    }

    @AfterAll
    fun stop() {
        if (::keto.isInitialized) keto.stop()
    }

    @Test
    fun sys_admin_allowed_on_project_without_organization() {
        assertTrue(allowed(staff("root"), Permission.PROJECT_UPDATE, EntityDetails(project = "projLegacy")))
        assertTrue(allowed(staff("root"), Permission.ORGANIZATION_CREATE, EntityDetails.global))
    }

    @Test
    fun project_admin_allowed_on_own_subject_denied_on_other_project() {
        assertTrue(allowed(staff("admA"), Permission.SUBJECT_UPDATE, EntityDetails(project = "projA", subject = "partA")))
        assertFalse(allowed(staff("admA"), Permission.SUBJECT_UPDATE, EntityDetails(project = "projB", subject = "partB")))
        // every check must allow: own subject, but scope names another project
        assertFalse(allowed(staff("admA"), Permission.SUBJECT_READ, EntityDetails(project = "projB", subject = "partA"), Permission.Entity.PROJECT))
        // a global entity stops at Platform
        assertFalse(allowed(staff("admA"), Permission.PROJECT_READ, EntityDetails.global))
    }

    @Test
    fun participant_allowed_on_self_denied_on_other_subject_same_project() {
        val partA = participant("partA")
        assertTrue(allowed(partA, Permission.MEASUREMENT_CREATE, EntityDetails(project = "projA", subject = "partA", source = srcA)))
        assertTrue(allowed(partA, Permission.MEASUREMENT_CREATE, EntityDetails(project = "projA", subject = "partA", source = "phone-A")))
        assertTrue(allowed(partA, Permission.MEASUREMENT_READ, EntityDetails(project = "projA", subject = "partA")))
        assertFalse(allowed(partA, Permission.MEASUREMENT_CREATE, EntityDetails(project = "projA", subject = "partA2")))
        assertFalse(allowed(participant("partA2"), Permission.MEASUREMENT_READ, EntityDetails(source = srcA)))
    }

    @Test
    fun org_admin_allowed_on_project_of_org() {
        val orgAdm = staff("orgAdmA")
        assertTrue(allowed(orgAdm, Permission.PROJECT_UPDATE, EntityDetails(project = "projA")))
        // scope ORGANIZATION with no organization named: resolved from the project
        assertTrue(allowed(orgAdm, Permission.PROJECT_UPDATE, EntityDetails(project = "projA"), Permission.Entity.ORGANIZATION))
        assertFalse(allowed(orgAdm, Permission.PROJECT_UPDATE, EntityDetails(project = "projB"), Permission.Entity.ORGANIZATION))
        assertFalse(allowed(orgAdm, Permission.PROJECT_UPDATE, EntityDetails(project = "projLegacy")))
    }

    @Test
    fun project_admin_cannot_update_user_outside_own_projects() {
        assertTrue(allowed(staff("admA"), Permission.USER_UPDATE, EntityDetails(user = "admA2")))
        assertFalse(allowed(staff("admA"), Permission.USER_UPDATE, EntityDetails(user = "admB")))
    }

    @Test
    fun scope_missing_from_token_denies_without_keto_call() = withAllowAllKeto { stub, calls ->
        val token = staff("root").copy(scopes = emptySet())
        assertFalse(runBlocking { stub.hasPermission(token, Permission.PROJECT_READ, EntityDetails(project = "projA")) })
        assertEquals(0, calls.get())
    }

    @Test
    fun client_credentials_allowed_without_keto_call() = withAllowAllKeto { stub, calls ->
        val token = staff("gateway").copy(grantType = "client_credentials", username = null)
        assertTrue(runBlocking { stub.hasPermission(token, Permission.MEASUREMENT_CREATE, EntityDetails(project = "projA", subject = "partA")) })
        assertEquals(0, calls.get())
    }

    @Test
    fun subject_id_falls_back_to_sub() {
        val partA = participant("partA")
        assertEquals("partA", partA.ketoSubjectId())
        assertEquals("admA", staff("admA").ketoSubjectId())
        assertTrue(allowed(partA, Permission.SUBJECT_READ, EntityDetails(project = "projA", subject = "partA")))
    }

    @Test
    fun keto_mode_denies_when_keto_errors() {
        val dead = KetoAuthorizationOracle(KetoReadClient("http://127.0.0.1:1"), relations)
        assertFalse(runBlocking { dead.hasPermission(staff("root"), Permission.PROJECT_READ, EntityDetails(project = "projA")) })
    }

    private fun allowed(
        token: RadarToken,
        permission: Permission,
        entity: EntityDetails,
        scope: Permission.Entity = permission.entity,
    ) = runBlocking { oracle.hasPermission(token, permission, entity, scope) }

    private fun staff(login: String) = token(subject = "kratos-$login", username = login)

    private fun participant(login: String) = token(subject = login, username = null)

    private fun token(subject: String, username: String?) = DataRadarToken(
        roles = emptySet(),
        scopes = Permission.scopes().toSet(),
        grantType = "authorization_code",
        subject = subject,
        username = username,
        expiresAt = Instant.now().plusSeconds(3600),
    )

    /** A stand-in Keto that allows everything and counts calls. */
    private fun withAllowAllKeto(block: (KetoAuthorizationOracle, AtomicInteger) -> Unit) {
        val calls = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                calls.incrementAndGet()
                val body = """{"allowed":true}""".toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            start()
        }
        try {
            block(KetoAuthorizationOracle(KetoReadClient("http://127.0.0.1:${server.address.port}"), relations), calls)
        } finally {
            server.stop(0)
        }
    }
}
