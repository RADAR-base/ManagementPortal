package org.radarbase.auth.keto

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.Timeout
import org.radarbase.auth.authorization.AuthorityReference
import org.radarbase.auth.authorization.RoleAuthority
import org.testcontainers.DockerClientFactory
import java.util.concurrent.TimeUnit

/**
 * Real Keto (oryd/keto:v26.2.0) loaded with the committed OPL and the projector's tuples: targeted
 * checks of the model (moved subject, source key spaces, depth). The full comparison with
 * [org.radarbase.auth.authorization.MPAuthorizationOracle] is KetoParityTest (Task 4), whose
 * `keto/parity-allowlist.txt` is the one list of expected differences. Skipped when Docker is unavailable.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(value = 150, unit = TimeUnit.SECONDS)
internal class KetoOplIntegrationTest {
    private lateinit var keto: KetoContainer
    private lateinit var readClient: KetoReadClient
    private lateinit var writeClient: KetoWriteClient
    private val plain = World { it }

    @BeforeAll
    fun start() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable, "Docker unavailable")
        keto = KetoContainer().also { it.start() }
        readClient = KetoReadClient(keto.readUrl)
        writeClient = KetoWriteClient(keto.writeUrl)
        writeTuples(plain.tuples() + collisionTuples)
    }

    @AfterAll
    fun stop() {
        if (::keto.isInitialized) keto.stop()
    }

    // ---------- tests ------------------------------------------------------------------------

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
    fun sys_admin_passes_a_single_project_subject_or_source_check() {
        val root = plain.login("root")
        // what a gateway authorizer asks: one check on the entity, no separate Platform check
        assertTrue(check(KetoObject(Ns.PROJECT, plain.pA1), "PROJECT_UPDATE", root))
        assertTrue(check(KetoObject(Ns.PROJECT, plain.pL), "PROJECT_DELETE", root), "legacy project, no organization")
        assertTrue(check(KetoObject(Ns.SUBJECT, plain.partMoved), "SUBJECT_UPDATE", root))
        // Source -> subject -> project -> platform -> sys_admins stays within depth five
        val src = KetoObject.sourceById(plain.source("srcA").id)
        assertTrue(check(src, "MEASUREMENT_CREATE", root))
        assertTrue(check(src, "SOURCE_DELETE", root, maxDepth = 5))
        // the platform link admits no one else
        assertFalse(check(KetoObject(Ns.PROJECT, plain.pB1), "PROJECT_UPDATE", plain.login("orgAdmA")))
    }

    // ---------- world ------------------------------------------------------------------------

    private class Caller(val key: String, val login: String, val roles: List<AuthorityReference>, val participant: Boolean, val removed: Boolean = false)

    private data class Src(val key: String, val id: String, val name: String, val subject: String?, val project: String?)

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
    }

    /** A participant renames her source to the victim's source id (security finding C1). */
    private val collisionTuples: Set<RelationTuple> = KetoTupleProjector.tuples(SubjectFacts("victim", setOf("pVictim"), "pVictim")) +
        KetoTupleProjector.tuples(SourceFacts("uuid-victim", "phone-victim", "victim", null)) +
        KetoTupleProjector.tuples(SubjectFacts("mallory", setOf("pMallory"), "pMallory")) +
        KetoTupleProjector.tuples(SourceFacts("uuid-mallory", "uuid-victim", "mallory", null)) +
        KetoTupleProjector.tuples(ProjectFacts("pMallory", null, setOf("malloryAdmin"), emptySet(), emptySet(), emptySet()))

    // ---------- Keto ---------------------------------------------------------------------------

    private fun check(o: KetoObject, permit: String, subjectId: String, maxDepth: Int = KetoReadClient.MAX_DEPTH): Boolean =
        runBlocking { readClient.check(o, permit, subjectId, maxDepth) }

    private fun writeTuples(tuples: Collection<RelationTuple>) = tuples.chunked(300).forEach { chunk ->
        runBlocking { writeClient.patch(chunk.toSet(), emptySet()) }
    }
}
