package org.radarbase.auth.keto

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Task 2 real-service tests: [KetoReadClient] / [KetoWriteClient] against real oryd/keto:v26.2.0
 * (awkward ids, pagination, large patches, concurrency, Keto paused or stopped).
 * Measurements are printed with the prefix `KETO-IT`. Skipped when Docker is unavailable.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(value = 300, unit = TimeUnit.SECONDS)
internal class KetoClientRealServiceTest {
    private lateinit var keto: KetoContainer
    private lateinit var read: KetoReadClient
    private lateinit var write: KetoWriteClient
    private val raw = HttpClient.newHttpClient()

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

    private fun project(name: String, admins: Set<String>) =
        KetoTupleProjector.tuples(ProjectFacts(name, "org-$name", admins, emptySet(), emptySet(), emptySet()))

    private fun log(msg: String) = println("KETO-IT $msg")

    @Test
    fun awkward_ids_round_trip_check_list_patch() = runBlocking {
        val ids = listOf(
            "with space", "O'Brien", "a@b.example", "x#y", "a:b:c", "50%", "%20", "a+b", "a b", "a/b/../c",
            "ünï日本😀", "x".repeat(300), "&namespace=Platform&object=radar", "a;b", "?q=1", "\"q\" \\ \t\n",
        )
        for (id in ids) {
            val obj = KetoObject(Ns.PROJECT, id)
            val tuples = project(id, setOf("u-$id"))
            write.patch(tuples, emptySet())
            assertTrue(read.check(obj, "PROJECT_READ", "u-$id"), id)
            assertFalse(read.check(obj, "PROJECT_READ", "u-other"), id)
            assertEquals(tuples.filter { it.obj == obj }.toSet(), read.list(obj), id)
        }
        // ids that differ only in characters a sloppy query encoder would merge must stay apart
        assertEquals(setOf("u-a+b"), read.list(KetoObject(Ns.PROJECT, "a+b")).mapNotNull { it.subjectId }.toSet())
        assertEquals(setOf("u-a b"), read.list(KetoObject(Ns.PROJECT, "a b")).mapNotNull { it.subjectId }.toSet())
        assertEquals(setOf("u-%20"), read.list(KetoObject(Ns.PROJECT, "%20")).mapNotNull { it.subjectId }.toSet())
        assertFalse(read.list(KetoObject.PLATFORM).any { it.subjectId == "u-&namespace=Platform&object=radar" })
        for (id in ids) {
            val obj = KetoObject(Ns.PROJECT, id)
            write.patch(emptySet(), project(id, setOf("u-$id")))
            assertFalse(read.check(obj, "PROJECT_READ", "u-$id"), id)
            assertEquals(emptySet<RelationTuple>(), read.list(obj), id)
        }
    }

    @Test
    fun list_paginates_over_more_than_one_page_and_terminates() = runBlocking {
        val obj = KetoObject(Ns.PROJECT, "paged")
        val tuples = project("paged", (1..250).map { "adm$it" }.toSet())
        write.patch(tuples, emptySet())
        // Keto's own first page, to prove more than one page exists
        val first = Json.parseToJsonElement(
            raw.send(
                HttpRequest.newBuilder(URI.create("${keto.readUrl}/relation-tuples?namespace=Project&object=paged")).build(),
                HttpResponse.BodyHandlers.ofString(),
            ).body(),
        ).jsonObject
        val pageSize = first["relation_tuples"]!!.jsonArray.size
        val nextToken = first["next_page_token"]?.jsonPrimitive?.content
        log("list: keto first page size=$pageSize next_page_token present=${!nextToken.isNullOrEmpty()}")
        assertTrue(pageSize < tuples.size && !nextToken.isNullOrEmpty())
        val t0 = System.nanoTime()
        val listed = read.list(obj)
        log("list: ${tuples.size} tuples in ${(System.nanoTime() - t0) / 1_000_000} ms")
        assertEquals(tuples.filter { it.obj == obj }.toSet(), listed)
        assertEquals(tuples.size, listed.size)
    }

    /**
     * Large patches, each size on its own container: with `dsn: memory`, a write cancelled by the
     * client's 2 s timeout wipes Keto's in-memory database ("Unable to locate the table").
     */
    @Test
    fun large_patch_5k_and_beyond() = runBlocking {
        fun describe(r: Result<*>) = r.exceptionOrNull()?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: "ok"
        for (n in listOf(5_000, 20_000, 50_000)) {
            val k = KetoContainer().also { it.start() }
            try {
                val r = KetoReadClient(k.readUrl)
                val w = KetoWriteClient(k.writeUrl)
                val obj = KetoObject(Ns.PROJECT, "bulk$n")
                val tuples = project("bulk$n", (1..n).map { "b$it" }.toSet())
                var t0 = System.nanoTime()
                val insert = runCatching { w.patch(tuples, emptySet()) }
                val insertMs = (System.nanoTime() - t0) / 1_000_000
                val present = runCatching { r.list(obj).size }
                log("patch insert n=$n -> ${describe(insert)} in $insertMs ms; list afterwards=${present.getOrNull() ?: describe(present)}")
                t0 = System.nanoTime()
                val delete = runCatching { w.patch(emptySet(), tuples) }
                val deleteMs = (System.nanoTime() - t0) / 1_000_000
                Thread.sleep(2_000)
                val left = runCatching { r.list(obj).size }
                log("patch delete n=$n -> ${describe(delete)} in $deleteMs ms; list afterwards=${left.getOrNull() ?: describe(left)}")
                assertTrue(insert.isSuccess || insert.exceptionOrNull() is KetoException)
                assertTrue(delete.isSuccess || delete.exceptionOrNull() is KetoException)
                if (n == 5_000) {
                    assertTrue(insert.isSuccess, "5k insert: ${insert.exceptionOrNull()}")
                    assertEquals(tuples.size, present.getOrThrow())
                }
            } finally {
                k.stop()
            }
        }
    }

    @Test
    fun patch_is_idempotent_for_existing_and_missing_tuples() {
        runBlocking {
            val t = project("idem", setOf("i1"))
            write.patch(t, emptySet())
            write.patch(t, emptySet()) // insert again
            assertEquals(t.size, read.list(KetoObject(Ns.PROJECT, "idem")).size)
            write.patch(emptySet(), t)
            write.patch(emptySet(), t) // delete again
            assertEquals(0, read.list(KetoObject(Ns.PROJECT, "idem")).size)
            // Finding F4: Keto applies inserts before deletes, so overlap would silently delete; refuse it.
            assertThrows<IllegalArgumentException> { runBlocking { write.patch(t, t) } }
        }
    }

    @Test
    fun concurrent_checks_64_x_200() {
        write.let { runBlocking { it.patch(project("conc", setOf("alice")), emptySet()) } }
        val port = URI.create(keto.readUrl).port
        val timeWaitBefore = timeWait(port)
        val latencies = ConcurrentLinkedQueue<Long>()
        val errors = AtomicInteger()
        val wrong = AtomicInteger()
        val obj = KetoObject(Ns.PROJECT, "conc")
        val t0 = System.nanoTime()
        runBlocking(Dispatchers.Default) {
            repeat(64) {
                launch {
                    repeat(200) { i ->
                        val s = System.nanoTime()
                        try {
                            if (read.check(obj, "PROJECT_READ", if (i % 2 == 0) "alice" else "bob") != (i % 2 == 0)) wrong.incrementAndGet()
                        } catch (e: KetoException) {
                            errors.incrementAndGet()
                        }
                        latencies += System.nanoTime() - s
                    }
                }
            }
        }
        val wallMs = (System.nanoTime() - t0) / 1_000_000
        val sorted = latencies.sorted()
        fun p(q: Double) = sorted[((sorted.size - 1) * q).toInt()] / 1_000_000.0
        val timeWaitAfter = timeWait(port)
        log("concurrency: ${sorted.size} checks in $wallMs ms, errors=$errors wrong=$wrong p50=${p(0.5)}ms p95=${p(0.95)}ms p99=${p(0.99)}ms max=${p(1.0)}ms TIME_WAIT to keto port before=$timeWaitBefore after=$timeWaitAfter")
        assertEquals(12_800, sorted.size)
        assertEquals(0, errors.get())
        assertEquals(0, wrong.get())
    }

    private fun timeWait(port: Int): Int = runCatching {
        ProcessBuilder("netstat", "-an", "-p", "tcp").start().inputStream.bufferedReader().readLines()
            .count { it.contains("TIME_WAIT") && Regex("[.:]$port\\s").containsMatchIn(it) }
    }.getOrDefault(-1)

    /**
     * Keto paused, then stopped: every call fails as [KetoException] within its timeout, and the
     * same client recovers after unpause. The paused write runs only after the recovery check: its
     * request reaches Keto at unpause with the client already gone, and with `dsn: memory` that
     * cancelled write transaction can drop Keto's in-memory database (every later call is HTTP 500).
     */
    @Test
    fun paused_keto_times_out_as_keto_exception_then_recovers() {
        runBlocking {
            val victim = KetoContainer().also { it.start() }
            try {
                val r = KetoReadClient(victim.readUrl)
                val w = KetoWriteClient(victim.writeUrl)
                w.patch(project("pz", setOf("a")), emptySet())
                assertTrue(r.check(KetoObject(Ns.PROJECT, "pz"), "PROJECT_READ", "a")) // pooled connection exists
                whilePaused(victim) {
                    failFast(
                        "paused",
                        "check" to { r.check(KetoObject(Ns.PROJECT, "pz"), "PROJECT_READ", "a") },
                        "list" to { r.list(KetoObject(Ns.PROJECT, "pz")) },
                        "check-new-client" to { KetoReadClient(victim.readUrl).check(KetoObject(Ns.PROJECT, "pz"), "PROJECT_READ", "a") },
                    )
                }
                assertTrue(r.check(KetoObject(Ns.PROJECT, "pz"), "PROJECT_READ", "a"), "client recovers after unpause")
                whilePaused(victim) { failFast("paused", "patch" to { w.patch(project("pz2", setOf("b")), emptySet()) }) }
                victim.dockerClient.stopContainerCmd(victim.containerId).exec()
                failFast(
                    "stopped",
                    "check" to { r.check(KetoObject(Ns.PROJECT, "pz"), "PROJECT_READ", "a") },
                    "list" to { r.list(KetoObject(Ns.PROJECT, "pz")) },
                    "patch" to { w.patch(project("pz3", setOf("c")), emptySet()) },
                )
            } finally {
                victim.stop()
            }
        }
    }

    private inline fun whilePaused(container: KetoContainer, block: () -> Unit) {
        container.dockerClient.pauseContainerCmd(container.containerId).exec()
        try {
            block()
        } finally {
            container.dockerClient.unpauseContainerCmd(container.containerId).exec()
        }
    }

    /** Each call throws [KetoException] within its timeout (reads 2 s, writes 10 s, plus slack). */
    private fun failFast(state: String, vararg calls: Pair<String, suspend () -> Unit>) {
        for ((name, call) in calls) {
            val t0 = System.nanoTime()
            val ex = assertThrows<KetoException> { runBlocking { call() } }
            val ms = (System.nanoTime() - t0) / 1_000_000
            log("$state $name -> ${ex.message} (cause ${ex.cause?.javaClass?.simpleName}) in $ms ms")
            assertTrue(ms < (if (name == "patch") 12_000 else 3_000), "$name took $ms ms")
        }
    }
}
