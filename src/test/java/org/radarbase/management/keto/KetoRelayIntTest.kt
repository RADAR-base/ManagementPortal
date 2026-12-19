package org.radarbase.management.keto

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.radarbase.auth.authorization.RoleAuthority
import org.radarbase.auth.keto.KetoContainer
import org.radarbase.auth.keto.KetoObject
import org.radarbase.auth.keto.KetoReadClient
import org.radarbase.auth.keto.KetoWriteClient
import org.radarbase.auth.keto.Ns
import org.radarbase.auth.keto.RelationTuple
import org.radarbase.auth.keto.SubjectSet
import org.radarbase.management.ManagementPortalTestApp
import org.radarbase.management.config.ManagementPortalProperties
import org.junit.jupiter.api.AfterEach
import java.time.Instant
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.junit.jupiter.SpringExtension
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import javax.persistence.EntityManager

@ExtendWith(SpringExtension::class)
@SpringBootTest(classes = [ManagementPortalTestApp::class])
class KetoRelayIntTest(
    @Autowired private val em: EntityManager,
    @Autowired private val queue: KetoSyncQueueRepository,
    @Autowired private val loader: KetoFactsLoader,
    @Autowired transactionManager: PlatformTransactionManager,
    @Autowired private val properties: ManagementPortalProperties,
) {
    private val template = TransactionTemplate(transactionManager)
    private val data = KetoTestData(em, template)
    private val read = KetoReadClient(keto.readUrl)
    private val write = KetoWriteClient(keto.writeUrl)

    // HSQLDB has no SKIP LOCKED; KetoSkipLockedPostgresIntTest covers the locking query
    private val relay = KetoRelay(queue, loader, read, write, template, skipLocked = false)

    @BeforeEach
    fun drainLeftovers() {
        properties.authorization.keto.writeUrl = "http://keto-write.invalid"
        drain()
    }

    @AfterEach
    fun unsetKeto() {
        properties.authorization.keto.writeUrl = null
    }

    private fun drain(r: KetoRelay = relay) {
        runBlocking { while (r.processBatch() > 0) { /* until nothing is left */ } }
    }

    private fun tuples(obj: KetoObject): Set<RelationTuple> = runBlocking { read.list(obj) }

    private fun project(name: String) = KetoObject(Ns.PROJECT, name)

    @Test
    fun project_admin_assignment_reaches_keto() {
        val p = data.name("p")
        val login = data.name("adm")
        data.project(p)
        data.grant(login, RoleAuthority.PROJECT_ADMIN, project = p)
        drain()
        assertTrue(RelationTuple(project(p), "admins", subjectId = login) in tuples(project(p)))
        assertTrue(
            tuples(KetoObject(Ns.USER, login)).any { it.relation == "projects" && it.subjectSet?.id == p },
            "user points at the project",
        )
    }

    @Test
    fun reconcile_keeps_tuples_whose_subject_set_is_not_mp_owned() {
        val p = data.name("p")
        val first = data.name("adm")
        val second = data.name("adm")
        data.project(p)
        data.grant(first, RoleAuthority.PROJECT_ADMIN, project = p)
        drain()
        val foreign = RelationTuple(project(p), "admins", subjectSet = SubjectSet("Other", "o", "x"))
        runBlocking { write.patch(insert = setOf(foreign), delete = emptySet()) }

        data.grant(second, RoleAuthority.PROJECT_OWNER, project = p)
        drain()

        val now = tuples(project(p))
        assertTrue(foreign in now, "tuple pointing outside MP's namespaces is left alone")
        assertTrue(RelationTuple(project(p), "owners", subjectId = second) in now, "MP's own tuples still reconcile")
    }

    @Test
    fun rename_removes_old_object_and_pointers() {
        val o = data.name("o")
        val p = data.name("p")
        val q = data.name("q")
        val login = data.name("adm")
        data.org(o)
        data.project(p, o)
        data.grant(login, RoleAuthority.PROJECT_ADMIN, project = p)
        drain()
        assertTrue(tuples(project(p)).isNotEmpty())

        data.renameProject(p, q)
        drain()

        assertTrue(tuples(project(p)).isEmpty(), "old project object cleared")
        assertTrue(tuples(project(q)).any { it.relation == "admins" && it.subjectId == login })
        val orgProjects = tuples(KetoObject(Ns.ORGANIZATION, o)).filter { it.relation == "projects" }.mapNotNull { it.subjectSet?.id }
        assertEquals(listOf(q), orgProjects, "organization points only at the new name")
        val userProjects = tuples(KetoObject(Ns.USER, login)).filter { it.relation == "projects" }.mapNotNull { it.subjectSet?.id }
        assertEquals(listOf(q), userProjects, "user points only at the new name")
    }

    @Test
    fun subject_move_updates_tuples() {
        val p1 = data.name("p1")
        val p2 = data.name("p2")
        val s = data.name("sub")
        data.project(p1)
        data.project(p2)
        data.subject(s, p1)
        drain()
        fun pointers(relation: String) =
            tuples(KetoObject(Ns.SUBJECT, s)).filter { it.relation == relation }.mapNotNull { it.subjectSet?.id }.toSet()
        assertEquals(setOf(p1), pointers("project"))

        data.moveSubject(s, p2)
        drain()

        assertEquals(setOf(p2), pointers("project"))
        assertEquals(setOf(p1), pointers("former_projects"))
    }

    @Test
    fun deleted_entity_clears_its_tuples() {
        val p = data.name("p")
        val s = data.name("sub")
        data.project(p)
        data.subject(s, p)
        val source = data.source(data.name("src"), subject = s, project = p)
        val id = source.sourceId!!.toString()
        drain()
        assertTrue(tuples(KetoObject.sourceById(id)).isNotEmpty())
        assertTrue(tuples(KetoObject.sourceByName(source.sourceName!!)).isNotEmpty())

        data.deleteSource(source.sourceId!!)
        drain()

        assertTrue(tuples(KetoObject.sourceById(id)).isEmpty())
        assertTrue(tuples(KetoObject.sourceByName(source.sourceName!!)).isEmpty())
    }

    @Test
    fun resync_fixes_injected_drift() {
        val p = data.name("p")
        val login = data.name("adm")
        data.project(p)
        data.grant(login, RoleAuthority.PROJECT_ADMIN, project = p)
        drain()
        runBlocking { relay.resyncAll() }
        assertEquals(0, runBlocking { relay.resyncAll() }, "in sync before the drift is injected")

        val real = RelationTuple(project(p), "admins", subjectId = login)
        val stray = RelationTuple(project(p), "admins", subjectId = "ghost-${login}")
        runBlocking { write.patch(insert = setOf(stray), delete = setOf(real)) }

        assertEquals(2, runBlocking { relay.resyncAll() })
        assertEquals(setOf(real), tuples(project(p)).filter { it.relation == "admins" }.toSet())
    }

    @Test
    fun keto_down_keeps_marker_and_counts_attempt() {
        val down = KetoRelay(queue, loader, KetoReadClient("http://127.0.0.1:1"), KetoWriteClient("http://127.0.0.1:1"), template, skipLocked = false)
        val p = data.name("p")
        data.project(p)
        runBlocking { down.processBatch() }

        val marker = queue.findAllByEntityTypeAndEntityKey(KetoEntityType.PROJECT, p).single()
        assertNull(marker.processedAt)
        assertEquals(1, marker.attempts)
        assertNotNull(marker.lastError)

        // retried later, not hammered: a second batch right away skips the backed-off row
        runBlocking { down.processBatch() }
        assertEquals(1, queue.findAllByEntityTypeAndEntityKey(KetoEntityType.PROJECT, p).single().attempts)
        // and once Keto is back the same marker succeeds
        drain()
        assertNotNull(queue.findAllByEntityTypeAndEntityKey(KetoEntityType.PROJECT, p).single().processedAt)
    }

    @Test
    fun one_failing_entity_does_not_stop_the_batch() {
        val before = data.name("a")
        val bad = data.name("bad")
        val after = data.name("z")
        data.project(before)
        data.project(bad)
        data.project(after)
        val failing = object : KetoFactsLoader(em) {
            override fun project(name: String) = if (name == bad) throw IllegalStateException("boom") else super.project(name)
        }
        val r = KetoRelay(queue, failing, read, write, template, skipLocked = false)
        runBlocking { r.processBatch() }
        fun marker(name: String) = queue.findAllByEntityTypeAndEntityKey(KetoEntityType.PROJECT, name).single()
        assertNotNull(marker(before).processedAt)
        assertNotNull(marker(after).processedAt)
        assertNull(marker(bad).processedAt)
        assertEquals(1, marker(bad).attempts)
        assertTrue(marker(bad).lastError!!.contains("boom"))
    }

    @Test
    fun processed_markers_older_than_seven_days_are_purged() {
        queue.deleteAll()
        val old = queue.save(KetoSyncQueue(KetoEntityType.PLATFORM, "radar", null).also { it.processedAt = Instant.now().minusSeconds(8 * 86_400) })
        val recent = queue.save(KetoSyncQueue(KetoEntityType.PLATFORM, "radar", null).also { it.processedAt = Instant.now().minusSeconds(86_400) })
        val pending = queue.save(KetoSyncQueue(KetoEntityType.PLATFORM, "radar", null))
        assertEquals(1, relay.purgeProcessed())
        assertEquals(setOf(recent.id, pending.id), queue.findAll().map { it.id }.toSet())
        assertTrue(old.id !in queue.findAll().map { it.id })
    }

    @Test
    fun owned_relations_must_be_default_pairs() {
        assertEquals(setOf("Project" to "admins"), KetoRelay.parseOwned(setOf("Project#admins")))
        assertEquals(KetoRelay.DEFAULT_OWNED, KetoRelay.parseOwned(emptySet()))
        org.junit.jupiter.api.assertThrows<IllegalArgumentException> { KetoRelay.parseOwned(setOf("Project#viewers")) }
        org.junit.jupiter.api.assertThrows<IllegalArgumentException> { KetoRelay.parseOwned(setOf("Project")) }
    }

    @Test
    fun resync_clears_soft_deleted_sources() {
        val p = data.name("p")
        val s = data.name("sub")
        data.project(p)
        data.subject(s, p)
        val source = data.source(data.name("src"), subject = s, project = p)
        drain()
        val stale = RelationTuple(KetoObject.sourceById(source.sourceId.toString()), "project", subjectSet = SubjectSet(Ns.PROJECT, p))
        data.commit { data.findSource(source.sourceId!!).deleted = true }
        // the marker path would clear it too; inject the stale tuple after draining to prove resync does
        drain()
        runBlocking { write.patch(insert = setOf(stale), delete = emptySet()) }
        assertTrue(runBlocking { relay.resyncAll() } >= 1)
        assertTrue(tuples(KetoObject.sourceById(source.sourceId.toString())).isEmpty())
    }

    companion object {
        private val keto = KetoContainer(
            namespaces = KetoContainer.NAMESPACES + "Other",
            extraOpl = "class Other implements Namespace {}",
        ).also { it.start() }

        @JvmStatic
        @AfterAll
        fun stopKeto() = keto.stop()
    }
}
