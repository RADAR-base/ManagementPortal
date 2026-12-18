package org.radarbase.auth.authorization

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.sun.management.UnixOperatingSystemMXBean
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.radarbase.auth.keto.KetoContainer
import org.radarbase.auth.keto.KetoObject
import org.radarbase.auth.keto.Ns
import org.radarbase.auth.keto.SubjectSet
import org.radarbase.auth.keto.KetoReadClient
import org.radarbase.auth.keto.KetoTupleProjector
import org.radarbase.auth.keto.KetoWriteClient
import org.radarbase.auth.keto.OrganizationFacts
import org.radarbase.auth.keto.PlatformFacts
import org.radarbase.auth.keto.ProjectFacts
import org.radarbase.auth.keto.RelationTuple
import org.radarbase.auth.keto.SourceFacts
import org.radarbase.auth.keto.SubjectFacts
import org.radarbase.auth.keto.UserFacts
import org.radarbase.auth.token.DataRadarToken
import org.radarbase.auth.token.RadarToken
import org.slf4j.LoggerFactory
import org.testcontainers.DockerClientFactory
import java.io.File
import java.lang.management.ManagementFactory
import java.net.InetSocketAddress
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Real-service and security tests: [KetoAuthorizationOracle], [ShadowAuthorizationOracle] and
 * [AuthorizationOracles] against real oryd/keto:v26.2.0 containers that this class starts, pauses
 * and stops itself. Measurements go to build/task3-real-service.txt.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
// load tests last: their thousands of client sockets (TIME_WAIT) can collide with Docker's random host ports
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@Timeout(value = 180, unit = TimeUnit.SECONDS)
internal class KetoOracleRealServiceTest {
    private lateinit var keto: KetoContainer
    private val report = StringBuilder()
    private val docker by lazy { DockerClientFactory.instance().client() }

    private val relations = object : EntityRelationService {
        override suspend fun findOrganizationOfProject(project: String): String? = mapOf("projA" to "orgA", "projB" to "orgB")[project]
        override suspend fun projectNames(): Collection<String> = listOf("projA", "projB")
        override suspend fun organizationNames(): Collection<String> = listOf("orgA", "orgB")
    }

    private val srcA = "3f2b6c1e-8a4d-4e0b-9c7a-1d2e3f4a5b6c"
    private val victimSrc = "9d1c2b3a-4e5f-4a6b-8c7d-0e1f2a3b4c5d"
    private val mallorySrc = "0a1b2c3d-4e5f-4061-8273-8495a6b7c8d9"
    private val malloryIdNamed = "1b2c3d4e-5f60-4172-8384-95a6b7c8d9e0"

    private val tuples: Set<RelationTuple> = KetoTupleProjector.tuples(PlatformFacts(setOf("root"))) +
        KetoTupleProjector.tuples(OrganizationFacts("orgA", setOf("orgAdmA"), setOf("projA"))) +
        KetoTupleProjector.tuples(OrganizationFacts("orgB", emptySet(), setOf("projB"))) +
        KetoTupleProjector.tuples(ProjectFacts("projA", "orgA", setOf("admA", "admA@clinic.example.org"), emptySet(), emptySet(), emptySet())) +
        KetoTupleProjector.tuples(ProjectFacts("projB", "orgB", setOf("admB"), emptySet(), emptySet(), emptySet())) +
        KetoTupleProjector.tuples(SubjectFacts("partA", setOf("projA"), "projA")) +
        KetoTupleProjector.tuples(SubjectFacts("partB", setOf("projB"), "projB")) +
        KetoTupleProjector.tuples(SourceFacts(srcA, "phone-A", "partA", "projA")) +
        KetoTupleProjector.tuples(UserFacts("admA", emptySet(), setOf("projA"))) +
        KetoTupleProjector.tuples(UserFacts("admB", emptySet(), setOf("projB"))) +
        // collision fixtures: mallory (projB) names one source as the victim's source UUID, another as "id:<victim UUID>"
        KetoTupleProjector.tuples(SourceFacts(victimSrc, "phone-victim", "partA", "projA")) +
        KetoTupleProjector.tuples(SubjectFacts("mallory", setOf("projB"), "projB")) +
        KetoTupleProjector.tuples(SourceFacts(mallorySrc, victimSrc, "mallory", "projB")) +
        KetoTupleProjector.tuples(SourceFacts(malloryIdNamed, "id:$victimSrc", "mallory", "projB"))

    @BeforeAll
    fun start() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable, "Docker unavailable")
        keto = startKeto()
    }

    @AfterAll
    fun stop() {
        if (::keto.isInitialized) keto.stop()
        File("build/task3-real-service.txt").apply { parentFile.mkdirs() }.writeText(report.toString())
    }

    // "Grp" stands in for a namespace another writer owns, whose members MP projects point at
    private fun startKeto(): KetoContainer = KetoContainer(
        namespaces = KetoContainer.NAMESPACES + "Grp",
        extraOpl = "class Grp implements Namespace {\n  related: {\n    m: User[]\n  }\n}",
    ).also {
        it.start()
        runBlocking { KetoWriteClient(it.writeUrl).patch(tuples, emptySet()) }
    }

    // ---------- 2. shadow under load with Keto paused ------------------------------------------

    private class LoadResult(
        val base: List<Double>, val healthy: List<Double>, val pausedPrimary: List<Double>, val paused: List<Double>,
        val allPrimary: Boolean, val sampler: Sampler, val childrenRightAfter: Int, val childrenAfterTimeout: Int,
        val idle: Sample, val afterUnpause: Sample, val before: Sample, val flood: Int, val pausedCalls: Int,
    )

    /**
     * 2,000 concurrent calls from 200 caller threads (runBlocking, as MP's AuthService does), three
     * interleaved rounds each: primary alone and shadow with Keto up; then, with Keto paused
     * (`docker pause`), primary alone and shadow. Then 3 s idle (past the 2 s HTTP timeout) and unpause.
     */
    private fun shadowLoad(pausedRounds: Int): LoadResult {
        val own = startKeto()
        var closeAfter: AutoCloseable? = null
        val pool = Executors.newFixedThreadPool(200)
        try {
            val primary = MPAuthorizationOracle(relations)
            val shadowOracle = ShadowAuthorizationOracle(primary, KetoAuthorizationOracle(KetoReadClient(own.readUrl), relations))
            closeAfter = shadowOracle
            val token = staffToken("admA", AuthorityReference(RoleAuthority.PROJECT_ADMIN, "projA"))
            val entity = EntityDetails(project = "projA", subject = "partA")
            var allPrimary = true
            fun p99(oracle: AuthorizationOracle): Double = pool.invokeAll(
                (1..2000).map {
                    Callable {
                        val t0 = System.nanoTime()
                        val d = runBlocking { oracle.hasPermission(token, Permission.SUBJECT_UPDATE, entity.copy()) }
                        if (!d) allPrimary = false
                        System.nanoTime() - t0
                    }
                },
            ).map { it.get() }.sorted().let { it[(it.size - 1) * 99 / 100] / 1_000_000.0 }
            val scopeJob = shadowScopeJob(shadowOracle)
            p99(primary)
            p99(shadowOracle)
            Thread.sleep(500)
            val base = mutableListOf<Double>()
            val healthy = mutableListOf<Double>()
            repeat(5) {
                base += p99(primary)
                healthy += p99(shadowOracle)
                Thread.sleep(300)
            }
            Thread.sleep(1000)
            val before = Sample.now()
            docker.pauseContainerCmd(own.containerId).exec()
            val sampler = Sampler().also { it.start() }
            val pausedPrimary = mutableListOf<Double>()
            val paused = mutableListOf<Double>()
            try {
                repeat(pausedRounds) {
                    pausedPrimary += p99(primary)
                    paused += p99(shadowOracle)
                }
            } finally {
                sampler.stopSampling()
            }
            val childrenRightAfter = scopeJob.children.count()
            val dumpRightAfter = threadSummary()
            Thread.sleep(3000)
            val childrenAfterTimeout = scopeJob.children.count()
            val idle = Sample.now()
            val dump = threadSummary()
            val unpausedAt = Instant.now().epochSecond
            docker.unpauseContainerCmd(own.containerId).exec()
            Thread.sleep(5000)
            val flood = ketoCheckRequestsSince(own, unpausedAt)
            val childrenAfterUnpause = scopeJob.children.count()
            val r = LoadResult(base, healthy, pausedPrimary, paused, allPrimary, sampler, childrenRightAfter, childrenAfterTimeout, idle, Sample.now(), before, flood, pausedRounds * 2000)
            synchronized(report) {
                report.appendLine("== shadow under load (2000 calls x 5 rounds, x $pausedRounds paused, 200 caller threads; p99 ms per round)")
                report.appendLine("  primary alone, Keto up:     ${r.base}")
                report.appendLine("  shadow, Keto up:            ${r.healthy}")
                report.appendLine("  primary alone, Keto paused: ${r.pausedPrimary}")
                report.appendLine("  shadow, Keto paused:        ${r.paused}")
                report.appendLine("  every decision = primary: ${r.allPrimary}")
                report.appendLine("  before pause: ${r.before}; during pause: ${r.sampler.summary()}")
                report.appendLine("  shadow scope children: right after=${r.childrenRightAfter}, +3 s=${r.childrenAfterTimeout}")
                report.appendLine("  paused, idle 3 s: ${r.idle}; 5 s after unpause: ${r.afterUnpause}")
                report.appendLine("  shadow scope children 5 s after unpause: $childrenAfterUnpause")
                report.appendLine("  threads right after the paused rounds:\n$dumpRightAfter")
                report.appendLine("  threads while paused, +3 s idle:\n$dump")
                report.appendLine("  Keto check requests handled after unpause: ${r.flood} (shadow calls made while paused: ${pausedRounds * 2000})")
            }
            return r
        } finally {
            pool.shutdownNow()
            closeAfter?.close()
            own.stop()
        }
    }

    /** Live threads by name (digits stripped), and the top frames of the coroutine and HTTP client workers. */
    private fun threadSummary(): String {
        val all = Thread.getAllStackTraces()
        val byName = all.keys.groupingBy { it.name.replace(Regex("\\d+"), "#") }.eachCount().entries.sortedByDescending { it.value }.take(8)
        val frames = all.filter { (t, _) -> "DefaultDispatcher" in t.name || "HttpClient" in t.name }
            .map { (t, st) -> t.name.replace(Regex("\\d+"), "#") + " " + t.state + " @ " + st.take(4).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}" } }
            .groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(8)
        return (byName.map { "    ${it.value} x ${it.key}" } + frames.map { "    ${it.value} x ${it.key}" }).joinToString("\n")
    }

    private fun List<Double>.median() = sorted()[size / 2]

    // Opt-in: thousands of connections through Docker Desktop's port forwarder can leave Docker unable to
    // publish random host ports for 1-2 minutes, failing the container tests that run next.
    @Test
    @EnabledIfEnvironmentVariable(named = "RADAR_AUTH_LOAD_TESTS", matches = "1")
    @Order(Int.MAX_VALUE - 1)
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun shadow_under_load_with_keto_paused() {
        val r = shadowLoad(pausedRounds = 1)
        assertTrue(r.allPrimary, "shadow changed a decision")
        assertEquals(0, r.childrenAfterTimeout, "shadow coroutines left after the timeout")
        assertTrue(r.sampler.maxThreads < r.sampler.startThreads + 300) { "threads grew: ${r.sampler.summary()}" }
        assertTrue(r.paused.median() < r.pausedPrimary.median() + 50) { "p99 shadow ${r.paused} vs primary ${r.pausedPrimary}" }
        assertTrue(r.healthy.median() < r.base.median() + 50) { "p99 shadow ${r.healthy} vs primary ${r.base}" }
        // at most maxInFlight (64) shadow checks are outstanding, so at most 64 stale ones reach Keto
        assertTrue(r.flood <= 64) { "${r.flood} stale checks reached Keto after it recovered" }
    }

    // Fixed by the shadow bulkhead; opt-in like the test above (10,000 calls through Docker's port forwarder)
    @Test
    @EnabledIfEnvironmentVariable(named = "RADAR_AUTH_LOAD_TESTS", matches = "1")
    @Order(Int.MAX_VALUE)
    @Timeout(value = 300, unit = TimeUnit.SECONDS)
    fun stalled_shadow_checks_are_dropped_not_replayed() {
        // 10,000 calls while paused. NOTE: each opens a connection through Docker Desktop's port forwarder, which
        // can leave Docker unable to publish random host ports for 1-2 minutes afterwards.
        val r = shadowLoad(pausedRounds = 5)
        assertEquals(0, r.childrenAfterTimeout, "shadow coroutines left 3 s after the calls")
        assertTrue(r.sampler.maxThreads < r.sampler.startThreads + 300 && r.idle.threads < r.before.threads + 300) {
            "threads grew: ${r.sampler.summary()}, idle ${r.idle}"
        }
        assertTrue(r.flood <= 64) { "${r.flood} stale checks reached Keto after it recovered" }
    }

    // ---------- 3. Keto mode with Keto stalled or stopped ---------------------------------------

    @Test
    fun keto_mode_denies_within_timeout_when_keto_paused_or_stopped() {
        val own = startKeto()
        try {
            val oracle = AuthorizationOracles.create(AuthorizationBackend.KETO, relations, own.readUrl)
            val root = staffToken("root")
            val entity = EntityDetails(project = "projA", subject = "partA")
            assertTrue(runBlocking { oracle.hasPermission(root, Permission.SUBJECT_DELETE, entity.copy()) }, "control")

            fun burst(label: String): Long {
                val t0 = System.nanoTime()
                val results = runBlocking(Dispatchers.IO) {
                    (1..200).map { async { oracle.hasPermission(root, Permission.SUBJECT_DELETE, entity.copy()) } }.awaitAll()
                }
                val ms = (System.nanoTime() - t0) / 1_000_000
                synchronized(report) { report.appendLine("== keto mode, $label: 200 calls, allowed=${results.count { it }}, wall=$ms ms") }
                assertTrue(results.none { it }, "$label: a call was allowed")
                return ms
            }

            docker.pauseContainerCmd(own.containerId).exec()
            val pausedMs = burst("Keto paused")
            docker.unpauseContainerCmd(own.containerId).exec()
            assertTrue(runBlocking { oracle.hasPermission(root, Permission.SUBJECT_DELETE, entity.copy()) }, "recovers after unpause")
            assertTrue(pausedMs < 3000, "paused: $pausedMs ms, request timeout is 2 s")

            own.stop()
            val stoppedMs = burst("Keto stopped")
            assertTrue(stoppedMs < 3000, "stopped: $stoppedMs ms")
        } finally {
            own.stop()
        }
    }

    // ---------- 4. factory ----------------------------------------------------------------------

    @Test
    fun user_granted_only_through_a_subject_set_sees_the_project() {
        runBlocking {
            KetoWriteClient(keto.writeUrl).patch(
                setOf(
                    RelationTuple(KetoObject(Ns.PROJECT, "projB"), "analysts", subjectSet = SubjectSet("Grp", "g", "m")),
                    RelationTuple(KetoObject("Grp", "g"), "m", subjectId = "alice"),
                ),
                emptySet(),
            )
        }
        val oracle = KetoAuthorizationOracle(KetoReadClient(keto.readUrl), relations)
        val alice = staffToken("alice")
        val referents = oracle.referentsByScope(alice, Permission.PROJECT_READ)
        assertEquals(setOf("projB"), referents.projects)
        assertEquals(emptySet<String>(), referents.organizations)
        assertFalse(referents.global)
        assertTrue(oracle.hasScope(alice, Permission.PROJECT_READ))
    }

    @Test
    fun keto_referents_cover_org_admins_and_platform_admins() {
        val oracle = KetoAuthorizationOracle(KetoReadClient(keto.readUrl), relations)
        // token roles are ignored: orgAdmA holds no role in its token
        assertEquals(setOf("orgA"), oracle.referentsByScope(staffToken("orgAdmA"), Permission.PROJECT_READ).organizations)
        assertTrue(oracle.referentsByScope(staffToken("root"), Permission.PROJECT_READ).global)
    }

    @Test
    fun user_with_no_tuple_sees_nothing() {
        val oracle = KetoAuthorizationOracle(KetoReadClient(keto.readUrl), relations)
        // a token role Keto does not back grants no listing
        val nobody = staffToken("nobody", AuthorityReference(RoleAuthority.PROJECT_ADMIN, "projA"))
        assertTrue(oracle.referentsByScope(nobody, Permission.PROJECT_READ).isEmpty())
        assertFalse(oracle.hasScope(nobody, Permission.PROJECT_READ))
    }

    @Test
    fun factory_backends_with_and_without_url() {
        assertTrue(AuthorizationOracles.create(AuthorizationBackend.TOKEN, relations, null) is MPAuthorizationOracle)
        assertTrue(AuthorizationOracles.create(AuthorizationBackend.TOKEN, relations, "http://127.0.0.1:1") is MPAuthorizationOracle)
        for (backend in listOf(AuthorizationBackend.SHADOW, AuthorizationBackend.KETO)) {
            for (url in listOf(null, "", "   ")) {
                assertThrows<IllegalArgumentException> { AuthorizationOracles.create(backend, relations, url) }
            }
        }
        val token = staffToken("admA", AuthorityReference(RoleAuthority.PROJECT_ADMIN, "projA"))
        // USER_UPDATE on a user of another project: MP allows (any staff role), Keto denies (USER_TIGHTENING)
        val probe = EntityDetails(user = "admB")
        val ketoOracle = AuthorizationOracles.create(AuthorizationBackend.KETO, relations, keto.readUrl)
        assertTrue(ketoOracle is KetoAuthorizationOracle)
        assertTrue(allowed(ketoOracle, token, Permission.SUBJECT_UPDATE, EntityDetails(project = "projA", subject = "partA")))
        assertFalse(allowed(ketoOracle, token, Permission.USER_UPDATE, probe))
        // the token oracle uses token roles only
        assertTrue(ketoOracle.hasScope(token, Permission.SUBJECT_UPDATE))

        val shadow = AuthorizationOracles.create(AuthorizationBackend.SHADOW, relations, keto.readUrl)
        assertTrue(shadow is ShadowAuthorizationOracle)
        withLog(ShadowAuthorizationOracle::class.java) { log ->
            assertTrue(allowed(shadow, token, Permission.USER_UPDATE, probe), "shadow returns the token decision")
            val line = log.await("authz_shadow_mismatch")
            assertTrue("primary=true" in line && "shadow=false" in line, line)
        }
        // trailing slash is accepted
        assertTrue(allowed(AuthorizationOracles.create(AuthorizationBackend.KETO, relations, keto.readUrl + "/"), staffToken("root"), Permission.ORGANIZATION_CREATE, EntityDetails.global))
        // a malformed URL fails at startup
        assertThrows<IllegalArgumentException> { AuthorizationOracles.create(AuthorizationBackend.KETO, relations, "not a url") }
    }

    // ---------- security: fail-open hunting ------------------------------------------------------

    @Test
    fun user_token_whose_sub_equals_client_id_is_not_client_credentials() = withCountingKeto { oracle, calls ->
        // e.g. an MP user whose login equals an OAuth client id, logged in through that client
        val spoof = DataRadarToken(
            roles = emptySet(), scopes = Permission.scopes().toSet(), grantType = "authorization_code",
            subject = "ManagementPortalapp", username = "ManagementPortalapp", clientId = "ManagementPortalapp",
            expiresAt = Instant.now().plusSeconds(3600),
        )
        // the grant type decides; Keto is asked (and, with no tuples, denies)
        assertFalse(spoof.isClientCredentials)
        assertFalse(allowed(oracle, spoof, Permission.SUBJECT_DELETE, EntityDetails(project = "projB", subject = "partB")))
        assertFalse(allowed(oracle, spoof, Permission.ORGANIZATION_DELETE, EntityDetails(organization = "orgA")))
        assertTrue(calls.get() > 0, "Keto asked")
        assertFalse(spoof.copy(grantType = null).isClientCredentials, "no grant type, but a username")
    }

    @Test
    fun missing_or_blank_caller_ids_deny() {
        val oracle = KetoAuthorizationOracle(KetoReadClient(keto.readUrl), relations)
        val base = DataRadarToken(roles = emptySet(), scopes = Permission.scopes().toSet(), grantType = "authorization_code", expiresAt = Instant.now().plusSeconds(3600))
        val e = EntityDetails(project = "projA", subject = "partA")
        assertFalse(allowed(oracle, base, Permission.SUBJECT_READ, e), "no username, no sub")
        assertFalse(allowed(oracle, base.copy(clientId = "c"), Permission.SUBJECT_READ, e), "no username, no sub, client id")
        assertFalse(allowed(oracle, base.copy(username = ""), Permission.SUBJECT_READ, e), "blank username")
        assertFalse(allowed(oracle, base.copy(subject = ""), Permission.SUBJECT_READ, e), "blank sub")
        // a blank username counts as absent and falls back to sub
        assertTrue(allowed(oracle, base.copy(username = "", subject = "root"), Permission.SUBJECT_READ, e))
        assertFalse(allowed(oracle, staffToken("root").copy(scopes = emptySet()), Permission.SUBJECT_READ, e), "empty scopes")
        assertFalse(allowed(oracle, staffToken("root").copy(scopes = setOf("SUBJECT.UPDATE")), Permission.SUBJECT_READ, e), "other scope")
    }

    @Test
    fun relation_service_failure_never_allows() {
        val failing = object : EntityRelationService {
            override suspend fun findOrganizationOfProject(project: String): String? = throw IllegalStateException("db down")
        }
        val oracle = KetoAuthorizationOracle(KetoReadClient(keto.readUrl), failing)
        val orgAdm = staffToken("orgAdmA")
        // ORGANIZATION scope with only a project named needs the lookup: it throws, nothing is allowed
        assertThrows<IllegalStateException> {
            runBlocking { oracle.hasPermission(orgAdm, Permission.PROJECT_UPDATE, EntityDetails(project = "projA"), Permission.Entity.ORGANIZATION) }
        }
        // the lookup returning null (legacy project / not found) drops the Organization object: only the project is checked
        val none = KetoAuthorizationOracle(KetoReadClient(keto.readUrl), object : EntityRelationService {
            override suspend fun findOrganizationOfProject(project: String): String? = null
        })
        assertFalse(allowed(none, orgAdm, Permission.PROJECT_UPDATE, EntityDetails(project = "projB"), Permission.Entity.ORGANIZATION))
        assertTrue(allowed(none, orgAdm, Permission.PROJECT_UPDATE, EntityDetails(project = "projA"), Permission.Entity.ORGANIZATION))
        // SYS_ADMIN is decided before the lookup
        assertTrue(allowed(oracle, staffToken("root"), Permission.PROJECT_UPDATE, EntityDetails(project = "projA"), Permission.Entity.ORGANIZATION))
        // shadow: the shadow's failure is logged by class name only and never changes the primary's answer
        withLog(ShadowAuthorizationOracle::class.java) { log ->
            val shadow = ShadowAuthorizationOracle(MPAuthorizationOracle(relations), oracle)
            assertTrue(allowed(shadow, staffToken("orgAdmA", AuthorityReference(RoleAuthority.ORGANIZATION_ADMIN, "orgA")), Permission.PROJECT_UPDATE, EntityDetails(project = "projA"), Permission.Entity.ORGANIZATION))
            val line = log.await("authz_shadow_error")
            assertTrue("error=IllegalStateException" in line && "db down" !in line, line)
        }
    }

    // ---------- security: Keto object ids -------------------------------------------------------

    @Test
    fun keto_syntax_in_names_is_opaque() {
        val oracle = KetoAuthorizationOracle(KetoReadClient(keto.readUrl), relations)
        val admA = staffToken("admA")
        // caller ids shaped like subject sets or other objects match nothing
        for (login in listOf("Project:projA#admins", "projA#admins", "Platform:radar#sys_admins", "admA#", "*", "admA\u0000", " admA")) {
            assertFalse(allowed(oracle, staffToken(login), Permission.SUBJECT_UPDATE, EntityDetails(project = "projA", subject = "partA")), login)
        }
        // entity names with Keto syntax address other objects only literally
        for (p in listOf("projA#admins", "projA:x", "Project:projA", "projA ", "projA/../projA", "projA%23")) {
            assertFalse(allowed(oracle, admA, Permission.PROJECT_UPDATE, EntityDetails(project = p)), p)
        }
        for (s in listOf("partA#self", "Subject:partA", "partA@x", "partB")) {
            assertFalse(allowed(oracle, admA, Permission.SUBJECT_UPDATE, EntityDetails(subject = s)), s)
        }
        // an email-shaped login works as a plain id
        assertTrue(allowed(oracle, staffToken("admA@clinic.example.org"), Permission.SUBJECT_UPDATE, EntityDetails(project = "projA", subject = "partA")))
    }

    @Test
    fun uuid_shape_rule_keeps_source_key_spaces_apart() {
        val oracle = KetoAuthorizationOracle(KetoReadClient(keto.readUrl), relations)
        val partA = participantToken("partA")
        val mallory = participantToken("mallory")
        val admB = staffToken("admB")
        fun src(s: String) = EntityDetails(source = s)
        assertTrue(allowed(oracle, partA, Permission.MEASUREMENT_CREATE, src(victimSrc)), "control: victim by id")
        // mallory named her source as the victim's source UUID: the value resolves to the victim's source, and she is denied
        assertFalse(allowed(oracle, mallory, Permission.MEASUREMENT_CREATE, src(victimSrc)))
        assertFalse(allowed(oracle, admB, Permission.SOURCE_DELETE, src(victimSrc)))
        // her source named "id:<victim UUID>" stays in the name key space
        assertTrue(allowed(oracle, mallory, Permission.MEASUREMENT_CREATE, src("id:$victimSrc")))
        assertTrue(allowed(oracle, admB, Permission.SOURCE_UPDATE, src("id:$victimSrc")))
        assertFalse(allowed(oracle, partA, Permission.MEASUREMENT_CREATE, src("id:$victimSrc")))
        // an upper-case UUID is canonicalised; braced and URN forms do not reach the source
        assertTrue(allowed(oracle, partA, Permission.MEASUREMENT_CREATE, src(srcA.uppercase())))
        assertFalse(allowed(oracle, partA, Permission.MEASUREMENT_CREATE, src("{$srcA}")))
        assertFalse(allowed(oracle, partA, Permission.MEASUREMENT_CREATE, src("urn:uuid:$srcA")))
        assertFalse(allowed(oracle, partA, Permission.MEASUREMENT_CREATE, src("name:phone-A")))
        assertTrue(allowed(oracle, partA, Permission.MEASUREMENT_CREATE, src("phone-A")))
        // mallory loses her UUID-named source by name (fail closed; such names are forbidden)
        assertFalse(allowed(oracle, mallory, Permission.MEASUREMENT_READ, src(victimSrc)))
        assertTrue(allowed(oracle, mallory, Permission.MEASUREMENT_READ, src(mallorySrc)))
    }

    // ---------- security: logs ---------------------------------------------------------------------

    @Test
    fun shadow_logs_carry_no_token_no_emails_and_no_raw_names() {
        withLog(ShadowAuthorizationOracle::class.java) { log ->
            val shadow = ShadowAuthorizationOracle(MPAuthorizationOracle(relations), KetoAuthorizationOracle(KetoReadClient(keto.readUrl), relations))
            val jwt = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ4In0.c2ln"
            val token = staffToken("admA@clinic.example.org", AuthorityReference(RoleAuthority.PROJECT_ADMIN, "projA")).copy(token = jwt)
            // forged second line through a newline in a request-supplied name
            val forged = "x\nauthz_shadow_mismatch permission=PROJECT_DELETE caller=root primary=true shadow=false"
            allowed(shadow, token, Permission.SUBJECT_UPDATE, EntityDetails(project = "projA", subject = forged))
            val line = log.await("authz_shadow_mismatch")
            assertFalse(jwt in line)
            // email-shaped logins are redacted; names are quoted and escaped
            assertTrue("caller=<redacted>" in line && "@" !in line, line)
            assertFalse('\n' in line, "no raw newline: $line")
            assertTrue("subject=\"x\\nauthz_shadow_mismatch permission=PROJECT_DELETE caller=root primary=true shadow=false\"" in line, line)
        }
    }

    // ---------- security: coroutines and blocking callers -------------------------------------------

    @Test
    fun blocking_callers_do_not_deadlock() {
        val ketoOracle = KetoAuthorizationOracle(KetoReadClient(keto.readUrl), relations)
        val shadow = ShadowAuthorizationOracle(MPAuthorizationOracle(relations), ketoOracle)
        val root = staffToken("root", AuthorityReference(RoleAuthority.SYS_ADMIN, null))
        val e = EntityDetails(project = "projA", subject = "partA")
        // a one-thread "Jersey/Tomcat" pool
        val single = Executors.newSingleThreadExecutor()
        try {
            for (oracle in listOf(ketoOracle, shadow)) {
                val ok = single.submit(Callable { (1..50).all { runBlocking { oracle.hasPermission(root, Permission.SUBJECT_READ, e.copy()) } } })
                assertTrue(ok.get(20, TimeUnit.SECONDS))
            }
        } finally {
            single.shutdownNow()
        }
        // every Dispatchers.Default thread blocked in runBlocking (e.g. a coroutine server calling blocking AuthService code)
        val threads = Runtime.getRuntime().availableProcessors() * 4
        for (oracle in listOf(ketoOracle, shadow)) {
            val done = AtomicInteger()
            runBlocking {
                kotlinx.coroutines.withTimeout(30_000) {
                    (1..threads).map {
                        async(Dispatchers.Default) {
                            repeat(20) { if (runBlocking { oracle.hasPermission(root, Permission.SUBJECT_READ, e.copy()) }) done.incrementAndGet() }
                        }
                    }.awaitAll()
                }
            }
            assertEquals(threads * 20, done.get())
        }
    }

    // ---------- helpers ------------------------------------------------------------------------------

    private fun allowed(
        oracle: AuthorizationOracle,
        token: RadarToken,
        permission: Permission,
        entity: EntityDetails,
        scope: Permission.Entity = permission.entity,
    ) = runBlocking { oracle.hasPermission(token, permission, entity, scope) }

    private fun staffToken(login: String, vararg roles: AuthorityReference) = DataRadarToken(
        roles = roles.toSet(), scopes = Permission.scopes().toSet(), grantType = "authorization_code",
        subject = "kratos-$login", username = login, clientId = "ManagementPortalapp", expiresAt = Instant.now().plusSeconds(3600),
    )

    private fun participantToken(login: String) = DataRadarToken(
        roles = emptySet(), scopes = Permission.scopes().toSet(), grantType = "authorization_code",
        subject = login, username = null, clientId = "aRMT", expiresAt = Instant.now().plusSeconds(3600),
    )

    /** The shadow oracle's private scope Job, to count in-flight shadow coroutines. */
    private fun shadowScopeJob(oracle: ShadowAuthorizationOracle): Job {
        val field = ShadowAuthorizationOracle::class.java.getDeclaredField("scope").apply { isAccessible = true }
        return (field.get(oracle) as CoroutineScope).coroutineContext[Job]!!
    }

    /** Lines in Keto's request log for check calls. */
    private fun ketoCheckRequestsSince(c: KetoContainer, epochSecond: Long): Int {
        val lines = StringBuilder()
        docker.logContainerCmd(c.containerId).withStdOut(true).withStdErr(true).withSince(epochSecond.toInt())
            .exec(object : com.github.dockerjava.api.async.ResultCallback.Adapter<com.github.dockerjava.api.model.Frame>() {
                override fun onNext(frame: com.github.dockerjava.api.model.Frame) {
                    synchronized(lines) { lines.append(String(frame.payload)) }
                }
            }).awaitCompletion(30, TimeUnit.SECONDS)
        return lines.lines().count { "/relation-tuples/check" in it && "started handling request" in it }
    }

    private fun withCountingKeto(block: (KetoAuthorizationOracle, AtomicInteger) -> Unit) {
        val calls = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                calls.incrementAndGet()
                val body = """{"allowed":false}""".toByteArray()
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

    private class Log(val appender: ListAppender<ILoggingEvent>) {
        fun await(marker: String): String {
            val deadline = System.nanoTime() + 15_000_000_000 // polls: a loaded machine logs late
            while (System.nanoTime() < deadline) {
                synchronized(appender.list) { appender.list.toList() }
                    .firstOrNull { marker in it.formattedMessage }?.let { return it.formattedMessage }
                Thread.sleep(10)
            }
            throw AssertionError("no $marker log line")
        }
    }

    private fun withLog(type: Class<*>, block: (Log) -> Unit) {
        val logger = LoggerFactory.getLogger(type) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block(Log(appender))
        } finally {
            logger.detachAppender(appender)
        }
    }

    private data class Sample(val threads: Int, val heapMb: Long, val fds: Long) {
        override fun toString() = "threads=$threads heap=${heapMb}MB fds=$fds"

        companion object {
            fun now(): Sample {
                val rt = Runtime.getRuntime()
                val os = ManagementFactory.getOperatingSystemMXBean() as? UnixOperatingSystemMXBean
                return Sample(Thread.activeCount(), (rt.totalMemory() - rt.freeMemory()) / 1_048_576, os?.openFileDescriptorCount ?: -1)
            }
        }
    }

    /** Samples threads, heap and open file descriptors every 25 ms. */
    private class Sampler : Thread("task3-sampler") {
        val startThreads = activeCount()
        @Volatile var maxThreads = 0
        @Volatile var maxHeapMb = 0L
        @Volatile var maxFds = 0L
        private val start = Sample.now()
        @Volatile private var running = true

        override fun run() {
            while (running) {
                val s = Sample.now()
                maxThreads = maxOf(maxThreads, s.threads)
                maxHeapMb = maxOf(maxHeapMb, s.heapMb)
                maxFds = maxOf(maxFds, s.fds)
                sleep(25)
            }
        }

        fun stopSampling() {
            running = false
            join()
        }

        fun summary() = "start($start) max threads=$maxThreads heap=${maxHeapMb}MB fds=$maxFds"
    }
}
