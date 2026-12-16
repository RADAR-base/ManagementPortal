package org.radarbase.management.keto

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtendWith
import org.radarbase.auth.authorization.RoleAuthority
import org.radarbase.management.ManagementPortalTestApp
import org.radarbase.management.config.ManagementPortalProperties
import org.radarbase.management.domain.Project
import org.hibernate.Session
import org.junit.jupiter.api.AfterEach
import org.radarbase.management.keto.KetoEntityType.ORGANIZATION
import org.radarbase.management.keto.KetoEntityType.PLATFORM
import org.radarbase.management.keto.KetoEntityType.PROJECT
import org.radarbase.management.keto.KetoEntityType.SOURCE
import org.radarbase.management.keto.KetoEntityType.SUBJECT
import org.radarbase.management.keto.KetoEntityType.USER
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.junit.jupiter.SpringExtension
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import javax.persistence.EntityManager

@ExtendWith(SpringExtension::class)
@SpringBootTest(classes = [ManagementPortalTestApp::class])
class KetoSyncMarkersIntTest(
    @Autowired private val em: EntityManager,
    @Autowired private val queue: KetoSyncQueueRepository,
    @Autowired transactionManager: PlatformTransactionManager,
    @Autowired private val properties: ManagementPortalProperties,
) {
    private val template = TransactionTemplate(transactionManager)
    private val data = KetoTestData(em, template)

    @BeforeEach
    fun clearMarkers() {
        properties.authorization.keto.writeUrl = "http://keto-write.invalid"
        queue.deleteAll()
    }

    @AfterEach
    fun unsetKeto() {
        properties.authorization.keto.writeUrl = null
    }

    private fun markers(type: KetoEntityType, key: String) = queue.findAllByEntityTypeAndEntityKey(type, key)

    private fun assertOne(type: KetoEntityType, key: String, previous: String? = null) {
        val found = markers(type, key)
        assertEquals(1, found.size, "markers for $type $key")
        assertEquals(previous, found.single().previousKey)
        assertEquals(0, found.single().attempts)
    }

    @Test
    fun organization_create_rename_delete() {
        val a = data.name("org-a")
        val b = data.name("org-b")
        data.org(a)
        assertOne(ORGANIZATION, a)
        queue.deleteAll()
        data.renameOrg(a, b)
        assertOne(ORGANIZATION, b, previous = a)
        queue.deleteAll()
        data.deleteOrg(b)
        assertOne(ORGANIZATION, b)
    }

    @Test
    fun project_create_rename_move_org_delete() {
        val o1 = data.name("o1")
        val o2 = data.name("o2")
        val p = data.name("p")
        val q = data.name("q")
        data.org(o1)
        data.org(o2)
        queue.deleteAll()
        data.project(p, o1)
        assertOne(PROJECT, p)
        assertOne(ORGANIZATION, o1)
        queue.deleteAll()
        data.renameProject(p, q)
        assertOne(PROJECT, q, previous = p)
        queue.deleteAll()
        data.moveProject(q, o2)
        assertOne(PROJECT, q)
        assertOne(ORGANIZATION, o1)
        assertOne(ORGANIZATION, o2)
        queue.deleteAll()
        data.deleteProject(q)
        assertOne(PROJECT, q)
        assertOne(ORGANIZATION, o2)
    }

    @Test
    fun role_assign_and_remove() {
        val p = data.name("p")
        val o = data.name("o")
        val login = data.name("staff")
        data.project(p)
        data.org(o)
        data.user(login)
        queue.deleteAll()
        data.grant(login, RoleAuthority.PROJECT_ADMIN, project = p)
        assertOne(USER, login)
        assertOne(SUBJECT, login)
        assertOne(PROJECT, p)
        assertTrue(markers(PLATFORM, "radar").isEmpty())
        queue.deleteAll()
        data.revoke(login, RoleAuthority.PROJECT_ADMIN, project = p)
        assertOne(USER, login)
        assertOne(PROJECT, p)
        queue.deleteAll()
        data.grant(login, RoleAuthority.ORGANIZATION_ADMIN, org = o)
        assertOne(ORGANIZATION, o)
    }

    @Test
    fun sys_admin_role_also_enqueues_platform() {
        val login = data.name("root")
        data.user(login)
        queue.deleteAll()
        data.grant(login, RoleAuthority.SYS_ADMIN)
        assertOne(PLATFORM, "radar")
        assertOne(USER, login)
    }

    @Test
    fun subject_create_move_deactivate_delete() {
        val p1 = data.name("p1")
        val p2 = data.name("p2")
        val s = data.name("sub")
        data.project(p1)
        data.project(p2)
        queue.deleteAll()
        data.subject(s, p1)
        assertOne(SUBJECT, s)
        assertOne(PROJECT, p1)
        queue.deleteAll()
        data.moveSubject(s, p2)
        assertOne(SUBJECT, s)
        assertOne(PROJECT, p1)
        assertOne(PROJECT, p2)
        queue.deleteAll()
        data.deactivateSubject(s)
        assertOne(SUBJECT, s)
        queue.deleteAll()
        data.deleteSubject(s)
        assertOne(SUBJECT, s)
    }

    @Test
    fun source_assign_unassign_rename_delete() {
        val p = data.name("p")
        val s = data.name("sub")
        data.project(p)
        data.subject(s, p)
        val source = data.source(data.name("src"), project = p)
        val id = source.sourceId!!
        assertOne(SOURCE, id.toString(), previous = source.sourceName)
        queue.deleteAll()
        data.assignSource(id, s)
        assertOne(SOURCE, id.toString(), previous = source.sourceName)
        queue.deleteAll()
        data.assignSource(id, null)
        assertOne(SOURCE, id.toString(), previous = source.sourceName)
        queue.deleteAll()
        val renamed = data.name("renamed")
        data.renameSource(id, renamed)
        assertOne(SOURCE, id.toString(), previous = source.sourceName)
        queue.deleteAll()
        data.deleteSource(id)
        assertOne(SOURCE, id.toString(), previous = renamed)
    }

    @Test
    fun user_create_and_delete() {
        val login = data.name("usr")
        data.user(login)
        assertOne(USER, login)
        queue.deleteAll()
        data.deleteUser(login)
        assertOne(USER, login)
    }

    @Test
    fun rolled_back_changes_leave_no_markers() {
        val org = data.name("rb-o")
        val project = data.name("rb-p")
        val login = data.name("rb-u")
        assertThrows<IllegalStateException> {
            template.execute {
                data.org(org)
                data.project(project, org)
                data.grant(login, RoleAuthority.PROJECT_ADMIN, project = project)
                em.flush()
                assertEquals(1, markers(PROJECT, project).size, "marker is visible inside the transaction")
                throw IllegalStateException("rollback")
            }
        }
        assertTrue(markers(ORGANIZATION, org).isEmpty())
        assertTrue(markers(PROJECT, project).isEmpty())
        assertTrue(markers(USER, login).isEmpty())
    }

    private fun changeRole(login: String, change: (org.radarbase.management.domain.Role) -> Unit) =
        data.findUser(login).roles.single().let(change)

    @Test
    fun role_update_marks_old_and_new_targets_and_holders() {
        val p1 = data.name("p1")
        val p2 = data.name("p2")
        val login = data.name("holder")
        data.project(p1)
        data.project(p2)
        data.grant(login, RoleAuthority.PROJECT_ADMIN, project = p1)
        queue.deleteAll()
        data.commit { changeRole(login) { it.project = data.findProject(p2) } }
        assertOne(PROJECT, p1)
        assertOne(PROJECT, p2)
        assertOne(USER, login)
        assertOne(SUBJECT, login)
        assertTrue(markers(PLATFORM, "radar").isEmpty())
        queue.deleteAll()
        data.commit { changeRole(login) { it.authority = em.find(org.radarbase.management.domain.Authority::class.java, RoleAuthority.SYS_ADMIN.authority) } }
        assertOne(PLATFORM, "radar")
        queue.deleteAll()
        data.commit { changeRole(login) { it.authority = em.find(org.radarbase.management.domain.Authority::class.java, RoleAuthority.PROJECT_ADMIN.authority) } }
        assertOne(PLATFORM, "radar")
    }

    @Test
    fun rolled_back_role_update_leaves_no_markers() {
        val p1 = data.name("p1")
        val p2 = data.name("p2")
        val login = data.name("holder")
        data.project(p1)
        data.project(p2)
        data.grant(login, RoleAuthority.PROJECT_ADMIN, project = p1)
        queue.deleteAll()
        assertThrows<IllegalStateException> {
            template.execute {
                changeRole(login) { it.project = data.findProject(p2) }
                em.flush()
                assertEquals(1, markers(PROJECT, p2).size)
                throw IllegalStateException("rollback")
            }
        }
        assertTrue(queue.findAll().isEmpty())
    }

    @Test
    fun detached_rename_without_old_state_is_still_marked() {
        val o1 = data.name("o1")
        val o2 = data.name("o2")
        data.org(o1)
        val detached = data.commit { data.findOrg(o1).also { em.detach(it) } }
        detached.name = o2
        queue.deleteAll()
        data.commit { em.unwrap(Session::class.java).update(detached) }
        assertOne(ORGANIZATION, o2, previous = o1)
        assertEquals(0, markers(ORGANIZATION, o1).size)
    }

    @Test
    fun no_markers_when_keto_write_url_is_unset() {
        properties.authorization.keto.writeUrl = null
        data.org(data.name("quiet"))
        data.grant(data.name("quiet-u"), RoleAuthority.SYS_ADMIN)
        assertTrue(queue.findAll().isEmpty())
    }
}
