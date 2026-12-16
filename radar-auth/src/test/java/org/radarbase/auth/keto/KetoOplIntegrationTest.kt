package org.radarbase.auth.keto

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.Timeout
import org.radarbase.auth.authorization.AuthorityReference
import org.radarbase.auth.authorization.EntityDetails
import org.radarbase.auth.authorization.EntityRelationService
import org.radarbase.auth.authorization.KetoAuthorizationOracle
import org.radarbase.auth.authorization.MPAuthorizationOracle
import org.radarbase.auth.authorization.Permission
import org.radarbase.auth.authorization.RoleAuthority
import org.radarbase.auth.token.DataRadarToken
import org.testcontainers.DockerClientFactory
import java.io.File
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Real Keto (oryd/keto:v26.2.0, default config) loaded with the committed OPL and the
 * projector's tuples, compared with [MPAuthorizationOracle] for every caller x permission x
 * entity shape, once with plain names and once with awkward ones. Every disagreement must match
 * `keto/expected-differences.txt` (test resources), the data Task 4 turns into its allowlist.
 * Skipped when Docker is unavailable.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(value = 150, unit = TimeUnit.SECONDS)
internal class KetoOplIntegrationTest {
    private lateinit var keto: KetoContainer
    private lateinit var readClient: KetoReadClient
    private lateinit var writeClient: KetoWriteClient
    private val plain = World { it }
    private val awkward = World(n = ::decorate)
    // Task 3: same worlds with real UUID source ids (R15/R27), own prefix so their tuples don't mix with the above
    private val plainUuid = World(realIds = true) { "U$it" }
    private val awkwardUuid = World(realIds = true) { decorate("U$it") }
    private val report = StringBuilder()

    @BeforeAll
    fun start() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable, "Docker unavailable")
        keto = KetoContainer().also { it.start() }
        readClient = KetoReadClient(keto.readUrl)
        writeClient = KetoWriteClient(keto.writeUrl)
        writeTuples(plain.tuples() + awkward.tuples() + collisionTuples + plainUuid.tuples() + awkwardUuid.tuples())
    }

    @AfterAll
    fun stop() {
        if (::keto.isInitialized) keto.stop()
        File("build/keto-it-report.txt").apply { parentFile.mkdirs() }.writeText(report.toString())
    }

    // ---------- tests ------------------------------------------------------------------------

    @Test
    fun matrix_plain_names() = matrix(plain, "plain")

    @Test
    fun matrix_awkward_names() = matrix(awkward, "awkward")

    @Test
    fun moved_subject_old_project_staff_only_read() {
        val admA = plain.login("admA")
        val subject = KetoObject(Ns.SUBJECT, plain.partMoved)
        val source = KetoObject.sourceById(plain.source("srcMoved").id)
        assertTrue(check(subject, "SUBJECT_READ", admA))
        assertTrue(check(subject, "MEASUREMENT_READ", admA))
        assertTrue(check(source, "SOURCE_READ", admA))
        assertFalse(check(subject, "SUBJECT_UPDATE", admA))
        assertFalse(check(subject, "SUBJECT_DELETE", admA))
        assertFalse(check(subject, "MEASUREMENT_CREATE", admA))
        assertFalse(check(source, "SOURCE_DELETE", admA))
        assertFalse(check(source, "MEASUREMENT_CREATE", admA))
        // the new project's staff can still write
        assertTrue(check(subject, "SUBJECT_UPDATE", plain.login("admB")))
    }

    @Test
    fun source_named_like_another_sources_id_gets_no_access_to_it() {
        val victim = KetoObject.sourceById("uuid-victim")
        assertTrue(check(victim, "MEASUREMENT_CREATE", "victim"), "control")
        assertFalse(check(victim, "MEASUREMENT_CREATE", "mallory"))
        assertFalse(check(victim, "MEASUREMENT_READ", "mallory"))
        assertFalse(check(victim, "SOURCE_DELETE", "malloryAdmin"))
        assertTrue(check(KetoObject.sourceByName("uuid-victim"), "MEASUREMENT_READ", "mallory"), "her own source, by name")
    }

    @Test
    fun unreachable_permits_deny_and_depth_five_suffices() {
        val orgAdmin = plain.login("orgAdmA")
        assertFalse(check(KetoObject(Ns.ORGANIZATION, plain.oA), "AUDIT_READ", orgAdmin))
        // deepest path: Source -> subject -> project -> organization -> admins
        val src = KetoObject.sourceById(plain.source("srcA").id)
        assertTrue(check(src, "SOURCE_READ", orgAdmin))
        assertFalse(check(src, "SOURCE_READ", orgAdmin, maxDepth = 4))
    }

    @Test
    @Timeout(value = 400, unit = TimeUnit.SECONDS)
    fun oracle_matrix_plain_uuid() = oracleMatrix(plainUuid, "oracle-plain")

    @Test
    @Timeout(value = 400, unit = TimeUnit.SECONDS)
    fun oracle_matrix_awkward_uuid() = oracleMatrix(awkwardUuid, "oracle-awkward")

    /**
     * Task 3: the real [KetoAuthorizationOracle] (steps 1-5, its own object mapping and UUID-shape
     * rule) against [MPAuthorizationOracle] for every caller x permission x probe. Disagreements
     * must match expected-differences.txt, and every decision must equal this test's step 3-4
     * reference ([ketoObjects] + raw checks, plus the R51 [ancestry] checks). Keto answers through a memoising pass-through, so each
     * distinct check reaches the real Keto once.
     */
    private fun oracleMatrix(w: World, label: String) {
        val relations = object : EntityRelationService {
            override suspend fun findOrganizationOfProject(project: String): String? = w.projectOrg[project]
        }
        val mp = MPAuthorizationOracle(relations)
        val probes = w.probes() + listOf(
            Probe("scopeOrg:projLegacy", Permission.Entity.ORGANIZATION, EntityDetails(project = w.pL)),
            Probe("scopeOrg:projGhost", Permission.Entity.ORGANIZATION, EntityDetails(project = w.n("projGhost"))),
            Probe("scopeProj:srcA", Permission.Entity.PROJECT, w.source("srcA").let { EntityDetails(project = it.project, subject = it.subject, source = it.id) }),
        )
        MemoProxy(keto.readUrl).use { proxy ->
            val client = KetoReadClient(proxy.url)
            val keto = KetoAuthorizationOracle(client, relations)
            val sem = Semaphore(64)
            class Out(val row: Row, val reference: Boolean)
            val outs = runBlocking(Dispatchers.IO) {
                w.callers.flatMap { c ->
                    val token = w.token(c)
                    probes.flatMap { pr ->
                        Permission.values().map { p ->
                            async {
                                sem.withPermit {
                                    val scope = pr.scope ?: p.entity
                                    val o = mp.hasPermission(token, p, pr.entity.copy(), scope)
                                    val k = keto.hasPermission(token, p, pr.entity.copy(), scope)
                                    val checks = ketoObjects(w, pr.entity.copy(), scope)
                                    val ref = client.check(KetoObject.PLATFORM, p.name, c.login) ||
                                        (checks != null && checks.all { client.check(it, p.name, c.login) } && ancestry(w, client, pr.entity))
                                    Out(Row(c.key, p, pr.label, o, k), ref)
                                }
                            }
                        }
                    }
                }.awaitAll()
            }
            val rows = outs.map { it.row }.filter { it.oracle != it.keto }
            val offReference = outs.filter { it.row.keto != it.reference }
            val rules = ExpectedDifference.load()
            val unexpected = rows.filter { r -> rules.none { it.matches(r) } }
            synchronized(report) {
                report.appendLine(
                    "== $label: ${outs.size} decisions, ${proxy.forwarded.get()} distinct Keto checks, ${rows.size} disagreements, " +
                        "${unexpected.size} unexpected, ${offReference.size} differ from the step 3-4 reference",
                )
                rules.forEach { rule -> report.appendLine("  ${rule.id}: ${rows.count { rule.matches(it) }}") }
                unexpected.groupBy { "${it.oracle}->${it.keto} ${it.permission.entity} ${it.caller} ${it.probe}" }
                    .forEach { (k, v) -> report.appendLine("  UNEXPECTED $k x${v.size} e.g. ${v.first().permission.name}") }
                offReference.take(20).forEach { report.appendLine("  OFF-REFERENCE ${it.row}") }
            }
            assertEquals(0, proxy.errors.get(), "Keto errors through the pass-through")
            assertTrue(offReference.isEmpty()) { "${offReference.size} oracle decisions differ from steps 3-4, e.g. ${offReference.take(5).map { it.row }}" }
            assertTrue(unexpected.isEmpty()) {
                "${unexpected.size} of ${rows.size} disagreements match no rule, e.g. " +
                    unexpected.take(5).joinToString { "${it.caller} ${it.permission.name} ${it.probe} oracle=${it.oracle} keto=${it.keto}" }
            }
        }
    }

    /** R51 reference: each ancestor the entity names is the stored one (source -> subject -> project, current or former -> organization). */
    private suspend fun ancestry(w: World, client: KetoReadClient, e: EntityDetails): Boolean {
        val source = e.source
        val subject = e.subject
        val project = e.project
        val organization = e.organization
        if (source != null && subject != null) {
            val src = if (source in w.sourceIds) KetoObject.sourceById(source) else KetoObject.sourceByName(source)
            if (!client.check(src, "subject", SubjectSet(Ns.SUBJECT, subject))) return false
        }
        if (subject != null && project != null) {
            val s = KetoObject(Ns.SUBJECT, subject)
            if (!client.check(s, "project", SubjectSet(Ns.PROJECT, project)) && !client.check(s, "former_projects", SubjectSet(Ns.PROJECT, project))) return false
        }
        if (project != null && organization != null) {
            if (!client.check(KetoObject(Ns.PROJECT, project), "organization", SubjectSet(Ns.ORGANIZATION, organization))) return false
        }
        return true
    }

    /** Forwards to Keto and memoises each distinct request (URL + body). */
    private class MemoProxy(target: String) : AutoCloseable {
        private val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
        private val cache = ConcurrentHashMap<String, CompletableFuture<HttpResponse<String>>>()
        private val pool = Executors.newFixedThreadPool(64)
        val forwarded = java.util.concurrent.atomic.AtomicInteger()
        val errors = java.util.concurrent.atomic.AtomicInteger()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 256).apply {
            executor = pool
            createContext("/") { ex ->
                val body = ex.requestBody.readAllBytes().decodeToString()
                val response = cache.computeIfAbsent(ex.requestURI.toString() + "\n" + body) {
                    forwarded.incrementAndGet()
                    client.sendAsync(
                        HttpRequest.newBuilder(URI.create(target + ex.requestURI)).header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                        HttpResponse.BodyHandlers.ofString(),
                    )
                }.get()
                if (response.statusCode() != 200) errors.incrementAndGet()
                val bytes = response.body().toByteArray()
                ex.sendResponseHeaders(response.statusCode(), bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            start()
        }
        val url = "http://127.0.0.1:${server.address.port}"

        override fun close() {
            server.stop(0)
            pool.shutdownNow()
        }
    }

    // ---------- matrix -----------------------------------------------------------------------

    private data class Row(val caller: String, val permission: Permission, val probe: String, val oracle: Boolean, val keto: Boolean)

    private fun matrix(w: World, label: String) {
        val oracle = MPAuthorizationOracle(object : EntityRelationService {
            override suspend fun findOrganizationOfProject(project: String): String? = w.projectOrg[project]
        })
        // Phase 1: oracle decisions, and the Keto checks each decision needs.
        class Case(val caller: Caller, val p: Permission, val probe: Probe, val oracle: Boolean, val checks: List<KetoObject>?)
        val cases = runBlocking {
            w.callers.flatMap { c ->
                val token = w.token(c)
                w.probes().flatMap { pr ->
                    Permission.values().map { p ->
                        val scope = pr.scope ?: p.entity
                        Case(c, p, pr, oracle.hasPermission(token, p, pr.entity, scope), ketoObjects(w, pr.entity, scope))
                    }
                }
            }
        }
        // Phase 2: every distinct Keto check once, in parallel.
        val distinct = cases.flatMapTo(HashSet()) { case ->
            (listOf(KetoObject.PLATFORM) + case.checks.orEmpty()).map { Triple(it, case.p.name, case.caller.login) }
        }.toList()
        val pool = Executors.newFixedThreadPool(16)
        val answers = try {
            pool.invokeAll(distinct.map { (o, p, s) -> Callable { check(o, p, s) } }, 120, TimeUnit.SECONDS)
                .mapIndexed { i, f -> distinct[i] to f.get() }.toMap()
        } finally {
            pool.shutdownNow()
        }
        // Phase 3: spec 5.2 steps 3-4 (scope gate and client credentials are not under test).
        val rows = cases.mapNotNull { case ->
            fun allowed(o: KetoObject) = answers.getValue(Triple(o, case.p.name, case.caller.login))
            val keto = allowed(KetoObject.PLATFORM) || (case.checks != null && case.checks.all { allowed(it) })
            if (keto != case.oracle) Row(case.caller.key, case.p, case.probe.label, case.oracle, keto) else null
        }
        val rules = ExpectedDifference.load()
        val unexpected = rows.filter { r -> rules.none { it.matches(r) } }
        File("build/keto-it-$label.tsv").writeText(
            rows.joinToString("\n") { "${it.oracle}\t${it.keto}\t${it.permission.name}\t${it.caller}\t${it.probe}" },
        )
        synchronized(report) {
            report.appendLine("== $label: ${cases.size} decisions, ${distinct.size} Keto checks, ${rows.size} disagreements, ${unexpected.size} unexpected")
            rules.forEach { rule -> report.appendLine("  ${rule.id}: ${rows.count { rule.matches(it) }}") }
            unexpected.groupBy { "${it.oracle}->${it.keto} ${it.permission.entity} ${it.caller} ${it.probe}" }
                .forEach { (k, v) -> report.appendLine("  UNEXPECTED $k x${v.size} e.g. ${v.first().permission.name}") }
        }
        assertTrue(unexpected.isEmpty()) {
            "${unexpected.size} of ${rows.size} disagreements match no rule in keto/expected-differences.txt, e.g. " +
                unexpected.take(5).joinToString { "${it.caller} ${it.permission.name} ${it.probe} oracle=${it.oracle} keto=${it.keto}" }
        }
    }

    /**
     * Spec 5.2 step 4 objects: the minimum entity's object, plus the scope's object when the entity
     * names one. A scope with nothing named adds no check: today's oracle then falls through to
     * the coarser entity (SOURCE -> SUBJECT -> PROJECT) that the minimum entity already covers.
     */
    private fun ketoObjects(w: World, e: EntityDetails, scope: Permission.Entity): List<KetoObject>? {
        val min = e.minimumEntityOrNull() ?: return null
        val objects = mutableListOf<KetoObject>()
        for (s in listOf(min, scope).distinct()) {
            objects += when (s) {
                Permission.Entity.ORGANIZATION -> (e.organization ?: e.project?.let { w.projectOrg[it] })?.let { KetoObject(Ns.ORGANIZATION, it) }
                Permission.Entity.PROJECT -> e.project?.let { KetoObject(Ns.PROJECT, it) }
                Permission.Entity.SUBJECT -> e.subject?.let { KetoObject(Ns.SUBJECT, it) }
                Permission.Entity.SOURCE, Permission.Entity.MEASUREMENT -> e.source
                    ?.let { if (it in w.sourceIds) KetoObject.sourceById(it) else KetoObject.sourceByName(it) }
                    ?: e.subject?.let { KetoObject(Ns.SUBJECT, it) }
                Permission.Entity.USER -> e.user?.let { KetoObject(Ns.USER, it) }
                // scopes with no Keto object (ROLE, SOURCETYPE, ...) add no check, as hasAuthority's `else -> true`
                else -> null
            } ?: continue
        }
        return objects.distinct()
    }

    /**
     * One line of `keto/expected-differences.txt`:
     * `id  direction  permissions  callers  probes  reason`. Fields are comma-separated globs
     * (`*` wildcard); a leading `!` negates the whole field. direction is `allow>deny`
     * (oracle allows, Keto denies) or `deny>allow`.
     */
    private class ExpectedDifference(val id: String, val direction: String, val permissions: String, val callers: String, val probes: String) {
        fun matches(r: Row) = direction == (if (r.oracle) "allow>deny" else "deny>allow") &&
            glob(permissions, r.permission.name) && glob(callers, r.caller) && glob(probes, r.probe)

        companion object {
            fun load(): List<ExpectedDifference> = ExpectedDifference::class.java.getResource("/keto/expected-differences.txt")!!
                .readText().lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
                .map { line ->
                    val f = line.split(Regex("\\s+"), limit = 6)
                    require(f.size == 6 && f[1] in setOf("allow>deny", "deny>allow")) { "bad rule: $line" }
                    ExpectedDifference(f[0], f[1], f[2], f[3], f[4])
                }

            private fun glob(field: String, value: String): Boolean {
                val negate = field.startsWith("!")
                val hit = field.removePrefix("!").split(',').any { g ->
                    Regex(g.split('*').joinToString(".*") { Regex.escape(it) }).matches(value)
                }
                return hit != negate
            }
        }
    }

    // ---------- world ------------------------------------------------------------------------

    private class Caller(val key: String, val login: String, val roles: List<AuthorityReference>, val participant: Boolean, val removed: Boolean = false)

    private data class Src(val key: String, val id: String, val name: String, val subject: String?, val project: String?)

    private class Probe(val label: String, val scope: Permission.Entity? = null, val entity: EntityDetails)

    private class World(val realIds: Boolean = false, val n: (String) -> String) {
        /** A source id: the decorated key, or (realIds) a UUID derived from it. */
        private fun sid(key: String) = if (realIds) UUID.nameUUIDFromBytes(n(key).toByteArray()).toString() else n(key)

        val oA = n("orgA")
        val oB = n("orgB")
        val pA1 = n("projA1")
        val pB1 = n("projB1")
        val pL = n("projLegacy")
        val projectOrg = mapOf(pA1 to oA, pB1 to oB)
        val partMoved = n("partMoved")

        private fun staff(key: String, vararg r: Pair<RoleAuthority, String?>) =
            Caller(key, n("u-$key"), r.map { AuthorityReference(it.first, it.second) }, false)

        private fun part(key: String, vararg r: Pair<RoleAuthority, String>, removed: Boolean = false) =
            Caller(key, n(key), r.map { AuthorityReference(it.first, it.second) }, true, removed)

        val staffCallers = listOf(
            staff("root", RoleAuthority.SYS_ADMIN to null),
            staff("orgAdmA", RoleAuthority.ORGANIZATION_ADMIN to oA),
            staff("orgAdmB", RoleAuthority.ORGANIZATION_ADMIN to oB),
            staff("admA", RoleAuthority.PROJECT_ADMIN to pA1),
            staff("ownA", RoleAuthority.PROJECT_OWNER to pA1),
            staff("affA", RoleAuthority.PROJECT_AFFILIATE to pA1),
            staff("anaA", RoleAuthority.PROJECT_ANALYST to pA1),
            staff("admB", RoleAuthority.PROJECT_ADMIN to pB1),
            staff("ownB", RoleAuthority.PROJECT_OWNER to pB1),
            staff("affB", RoleAuthority.PROJECT_AFFILIATE to pB1),
            staff("anaB", RoleAuthority.PROJECT_ANALYST to pB1),
            staff("admL", RoleAuthority.PROJECT_ADMIN to pL),
            staff("multi", RoleAuthority.PROJECT_ANALYST to pA1, RoleAuthority.PROJECT_ADMIN to pB1),
            staff("orgPlusProj", RoleAuthority.ORGANIZATION_ADMIN to oA, RoleAuthority.PROJECT_ANALYST to pB1),
            staff("nobody"),
        )
        val participants = listOf(
            part("partA", RoleAuthority.PARTICIPANT to pA1),
            part("partMoved", RoleAuthority.PARTICIPANT to pB1, RoleAuthority.INACTIVE_PARTICIPANT to pA1),
            part("partInactive", RoleAuthority.INACTIVE_PARTICIPANT to pA1),
            part("partRemoved", RoleAuthority.PARTICIPANT to pA1, removed = true),
            part("partL", RoleAuthority.PARTICIPANT to pL),
        )
        val callers = staffCallers + participants

        val sources = listOf(
            Src("srcA", sid("uuid-srcA"), n("phone-A"), login("partA"), pA1),
            Src("srcMoved", sid("uuid-srcMoved"), n("phone-Moved"), partMoved, pB1),
            Src("srcInactive", sid("uuid-srcInactive"), n("phone-Inactive"), login("partInactive"), pA1),
            Src("srcUnA", sid("uuid-srcUnA"), n("phone-UnA"), null, pA1),
            Src("srcLegacy", sid("uuid-srcLegacy"), n("phone-Legacy"), null, pL),
        )
        val sourceIds = sources.map { it.id }.toSet()

        fun login(key: String) = callers.first { it.key == key }.login
        fun source(key: String) = sources.first { it.key == key }

        private fun holders(role: RoleAuthority, ref: String) =
            staffCallers.filter { c -> c.roles.any { it.role == role && it.referent == ref } }.map { it.login }.toSet()

        fun tuples(): Set<RelationTuple> = buildSet {
            addAll(KetoTupleProjector.tuples(PlatformFacts(setOf(login("root")))))
            listOf(oA to setOf(pA1), oB to setOf(pB1)).forEach { (o, ps) ->
                addAll(KetoTupleProjector.tuples(OrganizationFacts(o, holders(RoleAuthority.ORGANIZATION_ADMIN, o), ps)))
            }
            listOf(pA1, pB1, pL).forEach { p ->
                addAll(
                    KetoTupleProjector.tuples(
                        ProjectFacts(
                            p, projectOrg[p],
                            holders(RoleAuthority.PROJECT_ADMIN, p), holders(RoleAuthority.PROJECT_OWNER, p),
                            holders(RoleAuthority.PROJECT_AFFILIATE, p), holders(RoleAuthority.PROJECT_ANALYST, p),
                        ),
                    ),
                )
            }
            participants.forEach { c ->
                val active = c.roles.firstOrNull { it.role == RoleAuthority.PARTICIPANT }?.referent
                addAll(KetoTupleProjector.tuples(SubjectFacts(c.login, c.roles.map { it.referent!! }.toSet(), active, c.removed)))
            }
            sources.forEach { addAll(KetoTupleProjector.tuples(SourceFacts(it.id, it.name, it.subject, it.project))) }
            staffCallers.forEach { c ->
                addAll(
                    KetoTupleProjector.tuples(
                        UserFacts(
                            c.login,
                            c.roles.filter { it.role.scope == RoleAuthority.Scope.ORGANIZATION }.map { it.referent!! }.toSet(),
                            c.roles.filter { it.role.scope == RoleAuthority.Scope.PROJECT }.map { it.referent!! }.toSet(),
                        ),
                    ),
                )
            }
        }

        fun probes(): List<Probe> = buildList {
            add(Probe("global", entity = EntityDetails()))
            listOf("orgA" to oA, "orgB" to oB, "orgGhost" to n("orgGhost")).forEach { (k, o) -> add(Probe("org:$k", entity = EntityDetails(organization = o))) }
            listOf("projA1" to pA1, "projB1" to pB1, "projLegacy" to pL, "projGhost" to n("projGhost")).forEach { (k, p) ->
                add(Probe("proj:$k", entity = EntityDetails(project = p)))
            }
            add(Probe("org+proj:A", entity = EntityDetails(organization = oA, project = pA1)))
            add(Probe("org+proj:mismatch", entity = EntityDetails(organization = oB, project = pA1)))
            participants.forEach { c ->
                val project = (c.roles.firstOrNull { it.role == RoleAuthority.PARTICIPANT } ?: c.roles.first()).referent!!
                add(Probe("subj+proj:${c.key}", entity = EntityDetails(project = project, subject = c.login)))
                add(Probe("subj-only:${c.key}", entity = EntityDetails(subject = c.login)))
            }
            add(Probe("subj+oldproj:partMoved", entity = EntityDetails(project = pA1, subject = partMoved)))
            add(Probe("subj+wrongproj:partA", entity = EntityDetails(project = pB1, subject = login("partA"))))
            add(Probe("subj:ghost", entity = EntityDetails(project = pA1, subject = n("ghostSubject"))))
            sources.forEach { s ->
                listOf("id" to s.id, "name" to s.name).forEach { (how, id) ->
                    add(Probe("src[$how]+subj+proj:${s.key}", entity = EntityDetails(project = s.project, subject = s.subject, source = id)))
                    add(Probe("src[$how]-only:${s.key}", entity = EntityDetails(source = id)))
                }
            }
            add(Probe("src:ghost+proj", entity = EntityDetails(project = pA1, source = n("ghostSrc"))))
            callers.forEach { add(Probe("user:${it.key}", entity = EntityDetails(user = it.login))) }
            add(Probe("user:ghost", entity = EntityDetails(user = n("ghostUser"))))
            add(Probe("scopeProj:projA1", Permission.Entity.PROJECT, EntityDetails(project = pA1)))
            add(Probe("scopeOrg:projA1", Permission.Entity.ORGANIZATION, EntityDetails(project = pA1)))
        }

        fun token(c: Caller) = DataRadarToken(
            roles = c.roles.toSet(),
            scopes = Permission.scopes().toSet(),
            sources = sources.filter { it.subject == c.login }.flatMap { listOf(it.id, it.name) },
            grantType = "authorization_code",
            subject = if (c.participant) c.login else "kratos-${c.key}",
            username = if (c.participant) null else c.login,
            expiresAt = Instant.now().plusSeconds(3600),
        )
    }

    /** A participant renames her source to the victim's source id (security finding C1). */
    private val collisionTuples: Set<RelationTuple> = KetoTupleProjector.tuples(SubjectFacts("victim", setOf("pVictim"), "pVictim")) +
        KetoTupleProjector.tuples(SourceFacts("uuid-victim", "phone-victim", "victim", null)) +
        KetoTupleProjector.tuples(SubjectFacts("mallory", setOf("pMallory"), "pMallory")) +
        KetoTupleProjector.tuples(SourceFacts("uuid-mallory", "uuid-victim", "mallory", null)) +
        KetoTupleProjector.tuples(ProjectFacts("pMallory", null, setOf("malloryAdmin"), emptySet(), emptySet(), emptySet()))

    private fun decorate(base: String): String = when ((base.hashCode() and 0x7fffffff) % 7) {
        0 -> "$base with space"
        1 -> "O'$base"
        2 -> "$base@clinic.example.org"
        3 -> "ünï-$base-日本語-😀"
        4 -> "$base#1:a:b"
        5 -> base + "x".repeat(300)
        else -> "$base \"q\" \\ / %20 ?x=1&y=2"
    }

    // ---------- Keto ---------------------------------------------------------------------------

    private fun check(o: KetoObject, permit: String, subjectId: String, maxDepth: Int = KetoReadClient.MAX_DEPTH): Boolean =
        runBlocking { readClient.check(o, permit, subjectId, maxDepth) }

    private fun writeTuples(tuples: Collection<RelationTuple>) = tuples.chunked(300).forEach { chunk ->
        runBlocking { writeClient.patch(chunk.toSet(), emptySet()) }
    }
}
