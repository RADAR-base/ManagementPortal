package org.radarbase.auth.authorization

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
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
import org.radarbase.auth.keto.RelationTuple
import org.radarbase.auth.keto.SourceFacts
import org.radarbase.auth.keto.SubjectFacts
import org.radarbase.auth.keto.UserFacts
import org.radarbase.auth.keto.defaultKetoHttpClient
import org.slf4j.LoggerFactory
import org.testcontainers.DockerClientFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Authenticator
import java.net.CookieHandler
import java.net.ProxySelector
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.time.Duration
import java.time.Instant
import java.util.Optional
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters

/**
 * The parity test (spec 6.1): [KetoAuthorizationOracle] on a real oryd/keto:v26.2.0, loaded with
 * the generated OPL and the projector's tuples, against [MPAuthorizationOracle] (token roles) for
 * every caller x [Permission] x entity shape x [Permission.Entity] scope. An entity shape is each
 * combination of organization, project, subject, source (by MP source id and by name, R27) and
 * user of the fixture world, or none.
 *
 * Every difference must match a line of `keto/parity-allowlist.txt` of its direction, whose reason
 * is one of [ALLOWED_REASONS]. A line that explains no difference (stale) or that also matches a
 * case where both oracles agree on the line's token side (too wide) fails the test. The world runs
 * twice, with plain and with awkward names, and both runs must decide every case alike. Skipped
 * when Docker is unavailable.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(value = 600, unit = TimeUnit.SECONDS)
internal class KetoParityTest {
    private lateinit var keto: KetoContainer
    private val plain = World { it }
    private val awkward = World(::decorate)
    private val report = StringBuilder()

    @BeforeAll
    fun start() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable, "Docker unavailable")
        keto = KetoContainer().also { it.start() }
        val write = KetoWriteClient(keto.writeUrl)
        runBlocking { (plain.tuples() + awkward.tuples()).chunked(500).forEach { write.patch(it.toSet(), emptySet()) } }
    }

    @AfterAll
    fun stop() {
        if (::keto.isInitialized) keto.stop()
        File("build/keto-parity-report.txt").apply { parentFile.mkdirs() }.writeText(report.toString())
    }

    @Test
    fun keto_equals_token_for_every_case_except_the_allowlist() {
        val allowlist = AllowlistLine.load()
        val errors = ListAppender<ILoggingEvent>().also { it.start() }
        val oracleLogger = LoggerFactory.getLogger(KetoAuthorizationOracle::class.java) as Logger
        oracleLogger.addAppender(errors)
        val (decisions, awkwardDecisions) = try {
            run(plain, "plain") to run(awkward, "awkward")
        } finally {
            oracleLogger.detachAppender(errors)
        }
        assertEquals(emptyList<String>(), errors.list.map { it.formattedMessage }.take(5), "Keto errors deny, so none may occur")
        assertTrue(decisions.contentEquals(awkwardDecisions)) { "plain and awkward names decide differently" }
        File("build/keto-parity-decisions.bin").writeBytes(decisions)

        // per allowlist line: differences it explains, and agreeing cases it could hide if Keto changed
        val hits = IntArray(allowlist.size)
        val tooWide = IntArray(allowlist.size)
        var differences = 0
        var unexpected = 0
        val examples = mutableListOf<String>()
        val linesFor = HashMap<String, List<Int>>() // by permission and scope
        File("build/keto-parity-unexpected.tsv").bufferedWriter().use { out ->
            plain.forEachCase { i, permission, scope, case ->
                val token = decisions[i].toInt() and TOKEN != 0
                val keto = decisions[i].toInt() and KETO != 0
                val lines = linesFor.getOrPut("$permission $scope") { allowlist.indices.filter { allowlist[it].matches(permission, scope) } }
                if (token != keto) {
                    differences++
                    var matched = false
                    lines.forEach { l ->
                        if (allowlist[l].tokenAllows == token && allowlist[l].matches(permission, scope, case)) {
                            hits[l]++
                            matched = true
                        }
                    }
                    if (!matched) {
                        out.write("${direction(token)}\t$permission\t$scope\t$case\n")
                        if (unexpected++ < 20) examples += "${direction(token)} $permission $scope $case"
                    }
                } else {
                    lines.forEach { l -> if (allowlist[l].tokenAllows == token && allowlist[l].matches(permission, scope, case)) tooWide[l]++ }
                }
            }
        }
        val stale = allowlist.filterIndexed { l, _ -> hits[l] == 0 }
        val wide = allowlist.filterIndexed { l, _ -> tooWide[l] > 0 }
        report.appendLine("== allowlist: ${allowlist.size} lines, $differences differences, $unexpected unexpected, ${stale.size} stale, ${wide.size} too wide")
        allowlist.forEachIndexed { l, line -> report.appendLine("  ${hits[l]} explained, ${tooWide[l]} could hide\t${line.text}") }

        assertTrue(unexpected == 0) {
            "$unexpected of $differences differences match no allowlist line (all in build/keto-parity-unexpected.tsv), e.g.\n" +
                examples.joinToString("\n")
        }
        assertTrue(stale.isEmpty()) { "stale allowlist lines (explain no difference):\n" + stale.joinToString("\n") { it.text } }
        assertTrue(wide.isEmpty()) {
            "allowlist lines that also match agreeing cases on their token side, which a future Keto change could hide behind:\n" +
                wide.joinToString("\n") { it.text }
        }
    }

    // ---------- matrix -----------------------------------------------------------------------

    /** Every decision of [w], indexed by [World.forEachCase]: bit [TOKEN] the token oracle, bit [KETO] the Keto oracle. */
    private fun run(w: World, label: String): ByteArray {
        val relations = object : EntityRelationService {
            override suspend fun findOrganizationOfProject(project: String): String? = w.projectOrg[project]
        }
        val token = MPAuthorizationOracle(relations)
        val memo = MemoHttpClient(defaultKetoHttpClient())
        // generous timeout: a timeout is a Keto error, which denies and would show up as a difference
        val ketoOracle = KetoAuthorizationOracle(KetoReadClient(keto.readUrl, memo, Duration.ofSeconds(30)), relations)
        val decisions = ByteArray(w.cases)
        val t0 = System.nanoTime()
        runBlocking(Dispatchers.Default) {
            w.callers.flatMapIndexed { ci, c ->
                val identity = w.token(c)
                Permission.values().mapIndexed { pi, p ->
                    async {
                        // each block writes its own indices only
                        w.shapes.forEachIndexed { si, shape ->
                            Permission.Entity.values().forEachIndexed { ei, scope ->
                                val t = token.hasPermission(identity, p, shape.entity.copy(), scope)
                                val k = ketoOracle.hasPermission(identity, p, shape.entity.copy(), scope)
                                decisions[w.index(ci, pi, si, ei)] = ((if (t) TOKEN else 0) or (if (k) KETO else 0)).toByte()
                            }
                        }
                    }
                }
            }.awaitAll()
        }
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertEquals(0, memo.failed.get(), "Keto answered non-200")
        val differ = decisions.count { it.toInt() == TOKEN || it.toInt() == KETO }
        report.appendLine(
            "== $label: ${w.callers.size} callers x ${Permission.values().size} permissions x ${w.shapes.size} shapes x " +
                "${Permission.Entity.values().size} scopes = ${w.cases} cases in $ms ms, ${memo.forwarded.get()} distinct Keto requests, " +
                "$differ differences (${decisions.count { it.toInt() == KETO }} where only Keto allows)",
        )
        return decisions
    }

    /**
     * Forwards each distinct Keto request (method, URI, body) once and replays its response, so
     * millions of decisions cost only the distinct checks. [KetoReadClient] reads bodies as strings.
     */
    private class MemoHttpClient(private val delegate: HttpClient) : HttpClient() {
        private val cache = ConcurrentHashMap<String, CompletableFuture<HttpResponse<String>>>()
        val forwarded = AtomicInteger()
        val failed = AtomicInteger()

        @Suppress("UNCHECKED_CAST")
        override fun <T> sendAsync(request: HttpRequest, handler: HttpResponse.BodyHandler<T>): CompletableFuture<HttpResponse<T>> =
            cache.computeIfAbsent("${request.method()} ${request.uri()}\n${body(request)}") {
                forwarded.incrementAndGet()
                delegate.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                    .whenComplete { r, _ -> if (r?.statusCode() != 200) failed.incrementAndGet() }
            } as CompletableFuture<HttpResponse<T>>

        override fun <T> sendAsync(
            request: HttpRequest,
            handler: HttpResponse.BodyHandler<T>,
            push: HttpResponse.PushPromiseHandler<T>?,
        ) = sendAsync(request, handler)

        override fun <T> send(request: HttpRequest, handler: HttpResponse.BodyHandler<T>): HttpResponse<T> = sendAsync(request, handler).get()

        private fun body(request: HttpRequest): String {
            val publisher = request.bodyPublisher().orElse(null) ?: return ""
            val out = ByteArrayOutputStream()
            val done = CompletableFuture<Unit>()
            publisher.subscribe(object : Flow.Subscriber<ByteBuffer> {
                override fun onSubscribe(s: Flow.Subscription) = s.request(Long.MAX_VALUE)
                override fun onNext(item: ByteBuffer) {
                    out.write(ByteArray(item.remaining()).also { item.get(it) })
                }
                override fun onError(t: Throwable) {
                    done.completeExceptionally(t)
                }
                override fun onComplete() {
                    done.complete(Unit)
                }
            })
            done.get()
            return out.toString(Charsets.UTF_8)
        }

        override fun cookieHandler(): Optional<CookieHandler> = delegate.cookieHandler()
        override fun connectTimeout(): Optional<Duration> = delegate.connectTimeout()
        override fun followRedirects(): Redirect = delegate.followRedirects()
        override fun proxy(): Optional<ProxySelector> = delegate.proxy()
        override fun sslContext(): SSLContext = delegate.sslContext()
        override fun sslParameters(): SSLParameters = delegate.sslParameters()
        override fun authenticator(): Optional<Authenticator> = delegate.authenticator()
        override fun version(): Version = delegate.version()
        override fun executor(): Optional<Executor> = delegate.executor()
    }

    // ---------- allowlist ----------------------------------------------------------------------

    /**
     * One line of `keto/parity-allowlist.txt`: `<permission> <scope> <case-id> # <direction> <reason>`.
     * Patterns are globs: `*` matches within one `/`-separated segment, `{a,b}` is a choice.
     * A case id is `caller/organization/project/subject/source/user` in fixture keys, `-` for none.
     * direction is `allow>deny` (token allows, Keto denies) or `deny>allow`.
     */
    private class AllowlistLine(val text: String, val tokenAllows: Boolean, permission: String, scope: String, case: String) {
        private val permission = glob(permission)
        private val scope = glob(scope)
        private val case = glob(case)

        fun matches(permission: String, scope: String) = this.permission.matches(permission) && this.scope.matches(scope)

        fun matches(permission: String, scope: String, case: String) = matches(permission, scope) && this.case.matches(case)

        companion object {
            fun load(): List<AllowlistLine> = AllowlistLine::class.java.getResource("/keto/parity-allowlist.txt")!!
                .readText().lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
                .map { line ->
                    val (pattern, comment) = line.split("#", limit = 2).map { it.trim() }.let { it[0] to it.getOrElse(1) { "" } }
                    val f = pattern.split(Regex("\\s+"))
                    require(f.size == 3 && f[2].count { it == '/' } == 5) { "allowlist line needs <permission> <scope> <case-id of 6 segments>: $line" }
                    val (dir, reason) = comment.split(" ", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
                    require(dir == direction(true) || dir == direction(false)) { "allowlist reason must start with a direction: $line" }
                    require(ALLOWED_REASONS.any { reason.startsWith(it) }) { "allowlist reason must start with one of $ALLOWED_REASONS: $line" }
                    AllowlistLine(line, dir == direction(true), f[0], f[1], f[2])
                }

            private fun glob(g: String): Regex = Regex(
                buildString {
                    var inChoice = false
                    for (ch in g) {
                        when {
                            ch == '*' -> append("[^/]*")
                            ch == '{' -> append("(?:").also { inChoice = true }
                            ch == '}' && inChoice -> append(")").also { inChoice = false }
                            ch == ',' && inChoice -> append("|")
                            else -> append(Regex.escape(ch.toString()))
                        }
                    }
                },
            )
        }
    }

    // ---------- world --------------------------------------------------------------------------

    private class Caller(val key: String, val login: String, val roles: List<AuthorityReference>, val participant: Boolean)

    private class Src(val key: String, val id: String, val name: String, val subject: String?, val project: String)

    private class Shape(val key: String, val entity: EntityDetails)

    /**
     * Brief's fixture: organizations o1, o2; projects p1, p2 in o1 and p3 in o2; one staff user
     * per role (sys admin, org admin of o1, admin/owner/affiliate/analyst of p1); subjects s1
     * (active in p1) and s2 (inactive in p1, active in p2); a source of s1 and an unassigned
     * source in p1, each with a real lower-case UUID id and a name. [n] names every entity.
     */
    private class World(val n: (String) -> String) {
        val o1 = n("o1")
        val o2 = n("o2")
        val p1 = n("p1")
        val p2 = n("p2")
        val p3 = n("p3")
        val projectOrg = mapOf(p1 to o1, p2 to o1, p3 to o2)

        private fun staff(key: String, role: RoleAuthority, referent: String?) =
            Caller(key, n("u-$key"), listOf(AuthorityReference(role, referent)), false)

        val staff = listOf(
            staff("sys", RoleAuthority.SYS_ADMIN, null),
            staff("oa1", RoleAuthority.ORGANIZATION_ADMIN, o1),
            staff("adm1", RoleAuthority.PROJECT_ADMIN, p1),
            staff("own1", RoleAuthority.PROJECT_OWNER, p1),
            staff("aff1", RoleAuthority.PROJECT_AFFILIATE, p1),
            staff("ana1", RoleAuthority.PROJECT_ANALYST, p1),
        )
        val s1 = Caller("s1", n("s1"), listOf(AuthorityReference(RoleAuthority.PARTICIPANT, p1)), true)
        val s2 = Caller(
            "s2", n("s2"),
            listOf(AuthorityReference(RoleAuthority.INACTIVE_PARTICIPANT, p1), AuthorityReference(RoleAuthority.PARTICIPANT, p2)), true,
        )
        val callers = staff + listOf(s1, s2)

        val sources = listOf(
            Src("srcS1", uuid("srcS1"), n("phone-s1"), s1.login, p1),
            Src("srcUn", uuid("srcUn"), n("phone-unassigned"), null, p1),
        )

        private fun uuid(key: String) = UUID.nameUUIDFromBytes(n(key).toByteArray()).toString()

        fun tuples(): Set<RelationTuple> = buildSet {
            fun holders(role: RoleAuthority, ref: String) = staff.filter { c -> c.roles.any { it.role == role && it.referent == ref } }.map { it.login }.toSet()
            addAll(KetoTupleProjector.tuples(PlatformFacts(staff.filter { c -> c.roles.any { it.role == RoleAuthority.SYS_ADMIN } }.map { it.login }.toSet())))
            listOf(o1 to setOf(p1, p2), o2 to setOf(p3)).forEach { (o, ps) ->
                addAll(KetoTupleProjector.tuples(OrganizationFacts(o, holders(RoleAuthority.ORGANIZATION_ADMIN, o), ps)))
            }
            listOf(p1, p2, p3).forEach { p ->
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
            listOf(s1, s2).forEach { c ->
                val active = c.roles.firstOrNull { it.role == RoleAuthority.PARTICIPANT }?.referent
                addAll(KetoTupleProjector.tuples(SubjectFacts(c.login, c.roles.map { it.referent!! }.toSet(), active)))
            }
            sources.forEach { addAll(KetoTupleProjector.tuples(SourceFacts(it.id, it.name, it.subject, it.project))) }
            staff.forEach { c ->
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

        /** Every combination of organization x project x subject x source (id or name) x user, each possibly absent. */
        val shapes: List<Shape> = shapes()

        val cases = callers.size * Permission.values().size * shapes.size * Permission.Entity.values().size

        fun index(caller: Int, permission: Int, shape: Int, scope: Int) =
            ((caller * Permission.values().size + permission) * shapes.size + shape) * Permission.Entity.values().size + scope

        /** Calls [action] for every case in index order. */
        inline fun forEachCase(action: (index: Int, permission: String, scope: String, case: String) -> Unit) {
            var i = 0
            callers.forEach { c ->
                Permission.values().forEach { p ->
                    shapes.forEach { shape ->
                        val case = "${c.key}/${shape.key}"
                        Permission.Entity.values().forEach { scope -> action(i++, p.name, scope.name, case) }
                    }
                }
            }
        }

        private fun shapes(): List<Shape> {
            val none = listOf("-" to null)
            val orgs = none + listOf("o1" to o1, "o2" to o2)
            val projects = none + listOf("p1" to p1, "p2" to p2, "p3" to p3)
            val subjects = none + listOf("s1" to s1.login, "s2" to s2.login)
            val srcs = none + sources.flatMap { listOf("${it.key}.id" to it.id, "${it.key}.name" to it.name) }
            val users = none + staff.map { it.key to it.login }
            return orgs.flatMap { o ->
                projects.flatMap { p ->
                    subjects.flatMap { s ->
                        srcs.flatMap { src ->
                            users.map { u ->
                                Shape(
                                    listOf(o, p, s, src, u).joinToString("/") { it.first },
                                    EntityDetails(organization = o.second, project = p.second, subject = s.second, source = src.second, user = u.second),
                                )
                            }
                        }
                    }
                }
            }
        }

        fun token(c: Caller) = org.radarbase.auth.token.DataRadarToken(
            roles = c.roles.toSet(),
            scopes = Permission.scopes().toSet(),
            sources = sources.filter { it.subject == c.login }.flatMap { listOf(it.id, it.name) },
            grantType = "authorization_code",
            subject = if (c.participant) c.login else "kratos-${c.key}",
            username = if (c.participant) null else c.login,
            expiresAt = Instant.now().plusSeconds(3600),
        )
    }

    private companion object {
        const val TOKEN = 2
        const val KETO = 1

        fun direction(tokenAllows: Boolean) = if (tokenAllows) "allow>deny" else "deny>allow"

        /** Spec 6.3 and 5.1, and the rulings that extend them (R-numbers: the project's ruling log). */
        val ALLOWED_REASONS = listOf(
            "mismatched project/subject pair (§6.3)",
            "user management outside own org/project (§5.1)",
            "R7: personal access only via Subject#self",
            "R16: former project keeps reads only",
            "R28: a scope the entity does not name adds no check",
            "R30: project role naming only an organization",
            "R51: ancestry mismatch is a mismatched pair (§6.3)",
        )

        fun decorate(base: String): String = when ((base.hashCode() and 0x7fffffff) % 7) {
            0 -> "$base with space"
            1 -> "O'$base"
            2 -> "$base@clinic.example.org"
            3 -> "ünï-$base-日本語-😀"
            4 -> "$base#1:a:b"
            5 -> base + "x".repeat(300)
            else -> "$base \"q\" \\ / %20 ?x=1&y=2"
        }
    }
}
