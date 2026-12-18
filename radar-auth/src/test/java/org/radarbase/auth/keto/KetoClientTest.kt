package org.radarbase.auth.keto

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
import org.junit.jupiter.api.assertThrows
import org.testcontainers.DockerClientFactory
import java.util.concurrent.TimeUnit

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(value = 120, unit = TimeUnit.SECONDS)
internal class KetoClientTest {
    private lateinit var keto: KetoContainer
    private lateinit var read: KetoReadClient
    private lateinit var write: KetoWriteClient

    @BeforeAll
    fun start() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable, "Docker unavailable")
        keto = KetoContainer().also { it.start() }
        read = KetoReadClient(keto.readUrl)
        write = KetoWriteClient(keto.writeUrl)
    }

    @AfterAll
    fun stop() {
        if (::keto.isInitialized) keto.stop()
    }

    private fun project(name: String, admin: String) =
        KetoTupleProjector.tuples(ProjectFacts(name, null, setOf(admin), emptySet(), emptySet(), emptySet()))

    @Test
    fun patch_then_check_allows_admin() = runBlocking {
        write.patch(project("p", "alice"), emptySet())
        assertTrue(read.check(KetoObject("Project", "p"), "PROJECT_UPDATE", "alice"))
        assertFalse(read.check(KetoObject("Project", "p"), "PROJECT_UPDATE", "bob"))
    }

    @Test
    fun check_and_list_with_awkward_names() = runBlocking {
        for (name in listOf("O'Brien study @x", "a#b:c d+e&f=g%20ü😀")) {
            val tuples = project(name, "a")
            write.patch(tuples, emptySet())
            assertTrue(read.check(KetoObject("Project", name), "PROJECT_READ", "a"), name)
            assertEquals(tuples.size, read.list(KetoObject("Project", name)).size, name)
        }
    }

    @Test
    fun list_follows_pages_and_returns_subject_sets() = runBlocking {
        val admins = (1..120).map { "adm$it" }.toSet()
        val tuples = KetoTupleProjector.tuples(ProjectFacts("big", "org-x", admins, emptySet(), emptySet(), emptySet()))
        write.patch(tuples, emptySet())
        val listed = read.list(KetoObject("Project", "big"))
        assertTrue(listed.size > 100, "got ${listed.size}")
        assertTrue(listed.any { it.subjectSet != null })
        assertTrue(listed.containsAll(tuples.filter { it.obj == KetoObject("Project", "big") }))
    }

    @Test
    fun patch_deletes() = runBlocking {
        val t = project("gone", "zed")
        write.patch(t, emptySet())
        assertTrue(read.check(KetoObject("Project", "gone"), "PROJECT_READ", "zed"))
        write.patch(emptySet(), t)
        assertFalse(read.check(KetoObject("Project", "gone"), "PROJECT_READ", "zed"))
        write.patch(emptySet(), emptySet())
    }

    @Test
    fun non_2xx_is_an_error_not_a_denial() {
        assertThrows<KetoException> { runBlocking { KetoReadClient(keto.writeUrl).check(KetoObject("Project", "p"), "PROJECT_READ", "x") } }
    }

    @Test
    fun unreachable_keto_throws() {
        assertThrows<KetoException> { runBlocking { KetoReadClient("http://127.0.0.1:1").check(KetoObject.PLATFORM, "PROJECT_READ", "x") } }
        assertThrows<KetoException> { runBlocking { KetoReadClient("http://127.0.0.1:1").list(KetoObject.PLATFORM) } }
        assertThrows<KetoException> {
            runBlocking { KetoWriteClient("http://127.0.0.1:1").patch(project("p", "a"), emptySet()) }
        }
    }

    /** Own container: a bulk write that times out (heavy load) can wipe an in-memory Keto, see [KetoContainer]. */
    @Test
    fun delete_of_5k_tuples_succeeds_in_chunks() {
        val own = KetoContainer().also { it.start() }
        try {
            val r = KetoReadClient(own.readUrl)
            val w = KetoWriteClient(own.writeUrl)
            val tuples = KetoTupleProjector.tuples(
                ProjectFacts("bulk5k", null, (1..5000).map { "b$it" }.toSet(), emptySet(), emptySet(), emptySet()),
            )
            runBlocking {
                w.patch(tuples, emptySet())
                assertEquals(tuples.size, r.list(KetoObject("Project", "bulk5k")).size)
                w.patch(emptySet(), tuples)
                assertEquals(0, r.list(KetoObject("Project", "bulk5k")).size)
            }
        } finally {
            own.stop()
        }
    }

    /** A request's max-depth can only lower the server limit (default 5), so the fixture must raise it. */
    @Test
    fun server_read_depth_limit_allows_six_hops() {
        val chain = KetoContainer("/keto/depth-chain.opl.ts", setOf("User", "Group")).also { it.start() }
        try {
            val r = KetoReadClient(chain.readUrl)
            val tuples = setOf(RelationTuple(KetoObject("Group", "g1"), "member", subjectId = "u")) +
                (2..8).map { RelationTuple(KetoObject("Group", "g$it"), "member", subjectSet = SubjectSet("Group", "g${it - 1}", "member")) }
            runBlocking {
                KetoWriteClient(chain.writeUrl).patch(tuples, emptySet())
                assertTrue(r.check(KetoObject("Group", "g7"), "member", "u"), "6 hops allowed at limit 10")
                assertFalse(r.check(KetoObject("Group", "g8"), "member", "u", maxDepth = 3))
            }
        } finally {
            chain.stop()
        }
    }
}
