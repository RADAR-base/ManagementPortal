package org.radarbase.auth.keto

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Client behaviour against a scripted stand-in for Keto (no Docker). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(value = 60, unit = TimeUnit.SECONDS)
internal class KetoClientStubTest {
    private lateinit var server: HttpServer
    private lateinit var base: String
    private val bodies = ConcurrentLinkedQueue<Pair<String, String>>()
    @Volatile private var handler: (HttpExchange) -> Unit = {}

    @BeforeAll
    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                try {
                    bodies += ex.requestMethod to ex.requestBody.readBytes().decodeToString()
                    handler(ex)
                } finally {
                    ex.close()
                }
            }
            executor = Executors.newCachedThreadPool()
            start()
        }
        base = "http://127.0.0.1:${server.address.port}"
    }

    @AfterAll
    fun stop() = server.stop(0)

    private fun respond(ex: HttpExchange, body: String) {
        val b = body.toByteArray()
        ex.sendResponseHeaders(200, b.size.toLong())
        ex.responseBody.write(b)
    }

    private fun tuples(n: Int) = (1..n).map { RelationTuple(KetoObject("Project", "p"), "admins", subjectId = "u$it") }.toSet()

    @Test
    fun check_with_wrong_shape_throws_but_false_denies() = runBlocking {
        for (body in listOf("{}", """{"allowed":null}""", """{"allowed":"true"}""", """{"allowed":1}""", "[true]")) {
            handler = { respond(it, body) }
            assertThrows<KetoException>(body) { runBlocking { KetoReadClient(base).check(KetoObject.PLATFORM, "X", "u") } }
        }
        handler = { respond(it, """{"allowed":false}""") }
        assertEquals(false, KetoReadClient(base).check(KetoObject.PLATFORM, "X", "u"))
        handler = { respond(it, """{"allowed":true}""") }
        assertEquals(true, KetoReadClient(base).check(KetoObject.PLATFORM, "X", "u"))
    }

    @Test
    fun patch_overlap_is_rejected_before_any_request() {
        bodies.clear()
        val t = tuples(1)
        assertThrows<IllegalArgumentException> { runBlocking { KetoWriteClient(base).patch(t, t) } }
        assertTrue(bodies.isEmpty())
    }

    @Test
    fun patch_chunks_to_1000_and_sends_all_deletes_before_inserts() = runBlocking {
        bodies.clear()
        handler = { it.sendResponseHeaders(204, -1) }
        val insert = tuples(1500)
        val delete = (1..2500).map { RelationTuple(KetoObject("Project", "q"), "admins", subjectId = "d$it") }.toSet()
        KetoWriteClient(base).patch(insert, delete)
        val actions = bodies.map { (m, b) ->
            assertEquals("PATCH", m)
            val deltas = Regex("\"action\":\"(insert|delete)\"").findAll(b).map { it.groupValues[1] }.toList()
            assertTrue(deltas.size <= 1000, "chunk of ${deltas.size}")
            assertEquals(1, deltas.toSet().size, "mixed chunk")
            deltas.first()
        }
        assertEquals(listOf("delete", "delete", "delete", "insert", "insert"), actions)
    }

    @Test
    fun failed_delete_chunk_stops_before_any_insert() {
        bodies.clear()
        handler = { it.sendResponseHeaders(500, -1) }
        assertThrows<KetoException> { runBlocking { KetoWriteClient(base).patch(tuples(5), tuples(1).map { it.copy(subjectId = "zz") }.toSet()) } }
        assertEquals(1, bodies.size)
    }

    @Test
    fun list_stops_on_repeated_page_token() {
        handler = { respond(it, """{"relation_tuples":[],"next_page_token":"same"}""") }
        assertThrows<KetoException> { runBlocking { KetoReadClient(base).list(KetoObject("Project", "p")) } }
    }

    @Test
    fun write_timeout_is_configurable_and_default_outlasts_reads() = runBlocking {
        handler = { Thread.sleep(1_200); it.sendResponseHeaders(204, -1) }
        assertThrows<KetoException> { KetoWriteClient(base, requestTimeout = java.time.Duration.ofMillis(300)).patch(tuples(1), emptySet()) }
        KetoWriteClient(base).patch(tuples(1), emptySet()) // default 10 s
        handler = { Thread.sleep(2_500); respond(it, """{"allowed":true}""") }
        assertThrows<KetoException> { KetoReadClient(base).check(KetoObject.PLATFORM, "X", "u") }
        Unit
    }

    @Test
    fun default_client_is_shared() {
        assertSame(defaultKetoHttpClient(), defaultKetoHttpClient())
    }
}
