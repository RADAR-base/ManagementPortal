package org.radarbase.auth.keto

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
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
import org.radarbase.auth.authorization.MPAuthorizationOracle
import org.radarbase.auth.authorization.Permission
import org.radarbase.auth.authorization.RoleAuthority
import org.radarbase.auth.token.DataRadarToken
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.Transferable
import org.testcontainers.utility.DockerImageName
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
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
    private val http = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(5))
        .build()
    private val callTimeout = Duration.ofSeconds(10)
    private lateinit var keto: GenericContainer<*>
    private lateinit var read: String
    private lateinit var write: String
    private val plain = World { it }
    private val awkward = World(::decorate)
    private val report = StringBuilder()

    @BeforeAll
    fun start() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable, "Docker unavailable")
        val config = """
            dsn: memory
            namespaces:
              location: file:///etc/keto/radar.opl.ts
            serve:
              read: {host: 0.0.0.0, port: 4466}
              write: {host: 0.0.0.0, port: 4467}
        """.trimIndent()
        keto = GenericContainer(DockerImageName.parse("oryd/keto:v26.2.0"))
            .withCopyToContainer(Transferable.of(File("src/main/resources/keto/radar.opl.ts").readBytes(), 420), "/etc/keto/radar.opl.ts")
            .withCopyToContainer(Transferable.of(config.toByteArray(), 420), "/etc/keto/keto.yml")
            .withCommand("serve", "-c", "/etc/keto/keto.yml")
            .withExposedPorts(4466, 4467)
            .waitingFor(Wait.forHttp("/health/ready").forPort(4466).withStartupTimeout(Duration.ofSeconds(60)))
        keto.start()
        read = "http://${keto.host}:${keto.getMappedPort(4466)}"
        write = "http://${keto.host}:${keto.getMappedPort(4467)}"
        writeTuples(plain.tuples() + awkward.tuples() + collisionTuples)
    }

    @AfterAll
    fun stop() {
        if (::keto.isInitialized) keto.stop()
        File("build/keto-it-report.txt").apply { parentFile.mkdirs() }.writeText(report.toString())
    }

    // ---------- tests ------------------------------------------------------------------------

    @Test
    fun namespaces_are_loaded() {
        val names = Json.parseToJsonElement(get("$read/namespaces")).jsonObject["namespaces"]!!.jsonArray
            .map { it.jsonObject["name"]!!.jsonPrimitive.content }.toSet()
        assertEquals(setOf("User", "Platform", "Organization", "Project", "Subject", "Source"), names)
    }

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

    private class World(val n: (String) -> String) {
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
            Src("srcA", n("uuid-srcA"), n("phone-A"), login("partA"), pA1),
            Src("srcMoved", n("uuid-srcMoved"), n("phone-Moved"), partMoved, pB1),
            Src("srcInactive", n("uuid-srcInactive"), n("phone-Inactive"), login("partInactive"), pA1),
            Src("srcUnA", n("uuid-srcUnA"), n("phone-UnA"), null, pA1),
            Src("srcLegacy", n("uuid-srcLegacy"), n("phone-Legacy"), null, pL),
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

    // ---------- HTTP (JSON bodies, so ids need no URL encoding) -------------------------------

    private fun check(o: KetoObject, permit: String, subjectId: String, maxDepth: Int? = null): Boolean {
        val body = buildJsonObject {
            put("namespace", o.namespace)
            put("object", o.id)
            put("relation", permit)
            put("subject_id", subjectId)
        }
        val resp = send(HttpRequest.newBuilder(URI.create("$read/relation-tuples/check/openapi" + (maxDepth?.let { "?max-depth=$it" } ?: "")))
            .POST(HttpRequest.BodyPublishers.ofString(body.toString())))
        check(resp.statusCode() == 200) { "Keto check ${o.namespace}#$permit -> ${resp.statusCode()} ${resp.body()}" }
        return Json.parseToJsonElement(resp.body()).jsonObject["allowed"]!!.jsonPrimitive.boolean
    }

    private fun get(url: String): String = send(HttpRequest.newBuilder(URI.create(url)).GET())
        .also { check(it.statusCode() == 200) { "GET $url -> ${it.statusCode()}" } }.body()

    private fun writeTuples(tuples: Collection<RelationTuple>) = tuples.chunked(300).forEach { chunk ->
        val body = JsonArray(chunk.map { t -> buildJsonObject { put("action", "insert"); put("relation_tuple", json(t)) } })
        val resp = send(HttpRequest.newBuilder(URI.create("$write/admin/relation-tuples")).method("PATCH", HttpRequest.BodyPublishers.ofString(body.toString())))
        check(resp.statusCode() in 200..299) { "write failed ${resp.statusCode()} ${resp.body()}" }
    }

    private fun json(t: RelationTuple): JsonObject = buildJsonObject {
        put("namespace", t.obj.namespace)
        put("object", t.obj.id)
        put("relation", t.relation)
        if (t.subjectId != null) {
            put("subject_id", t.subjectId)
        } else {
            put(
                "subject_set",
                buildJsonObject {
                    put("namespace", t.subjectSet!!.namespace)
                    put("object", t.subjectSet.id)
                    put("relation", t.subjectSet.relation ?: "")
                },
            )
        }
    }

    private fun send(request: HttpRequest.Builder): HttpResponse<String> =
        http.send(request.header("Content-Type", "application/json").timeout(callTimeout).build(), HttpResponse.BodyHandlers.ofString())
}
