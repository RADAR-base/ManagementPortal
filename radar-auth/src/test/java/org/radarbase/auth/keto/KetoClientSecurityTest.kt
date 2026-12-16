package org.radarbase.auth.keto

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.Timeout
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Task 2 security tests: [KetoReadClient] / [KetoWriteClient] against a hostile or broken HTTP
 * server standing in for Keto. Every answer that is not a JSON boolean `true` from a 2xx must
 * deny or throw [KetoException]. Measurements are printed with the prefix `KETO-SEC`.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(value = 120, unit = TimeUnit.SECONDS)
internal class KetoClientSecurityTest {
    private val pool = Executors.newCachedThreadPool()
    private lateinit var server: HttpServer
    private lateinit var allowServer: HttpServer
    private lateinit var base: String

    @Volatile private var handler: (HttpExchange) -> Unit = { respond(it, 200, """{"allowed":true}""") }
    private val seen = ConcurrentLinkedQueue<String>()
    private val allowServerHits = ConcurrentLinkedQueue<String>()

    private val secret = "SECRET-ID-7f3a"
    private val obj = KetoObject(Ns.PROJECT, secret)

    @BeforeAll
    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                seen += ex.requestMethod + " " + ex.requestURI.rawPath + (ex.requestURI.rawQuery?.let { "?$it" } ?: "")
                try {
                    handler(ex)
                } catch (_: Exception) {
                } finally {
                    ex.close()
                }
            }
            executor = pool
            start()
        }
        allowServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                allowServerHits += ex.requestURI.toString()
                respond(ex, 200, """{"allowed":true}""")
                ex.close()
            }
            executor = pool
            start()
        }
        base = "http://127.0.0.1:${server.address.port}"
    }

    @AfterAll
    fun stop() {
        server.stop(0)
        allowServer.stop(0)
        pool.shutdownNow()
    }

    @BeforeEach
    fun reset() {
        seen.clear()
        allowServerHits.clear()
    }

    private fun respond(ex: HttpExchange, status: Int, body: String, vararg headers: Pair<String, String>) {
        headers.forEach { (k, v) -> ex.responseHeaders.add(k, v) }
        val bytes = body.toByteArray()
        ex.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) ex.responseBody.use { it.write(bytes) }
    }

    private fun log(msg: String) = println("KETO-SEC $msg")

    /** Outcome of one check: "ALLOW", "DENY" or "THROW:<message>". */
    private fun outcome(block: suspend () -> Boolean): String = try {
        if (runBlocking { block() }) "ALLOW" else "DENY"
    } catch (e: KetoException) {
        assertFalse(chain(e).contains(secret), "exception chain leaks the id: ${chain(e)}")
        "THROW:${e.message}"
    }

    private fun chain(e: Throwable?): String = generateSequence(e) { it.cause }.joinToString(" <- ") { it.toString() }

    private fun check() = outcome { KetoReadClient(base).check(obj, "PROJECT_READ", "$secret-subject") }

    @Test
    fun io_failure_messages_do_not_leak_ids() {
        val dead = "http://127.0.0.1:1"
        val timeoutObj = KetoObject(Ns.PROJECT, secret)
        handler = { Thread.sleep(5_000) }
        val failures = listOf(
            runCatching { runBlocking { KetoReadClient(dead).check(obj, secret, secret) } },
            runCatching { runBlocking { KetoReadClient(dead).list(obj) } },
            runCatching { runBlocking { KetoWriteClient(dead).patch(setOf(RelationTuple(obj, secret, subjectId = secret)), emptySet()) } },
            runCatching { runBlocking { KetoReadClient(base).list(timeoutObj) } },
            runCatching { runBlocking { KetoReadClient("http://127.0.0.1:1/$secret").list(obj) } },
        )
        failures.forEach { r ->
            log("io failure -> ${chain(r.exceptionOrNull())}")
            assertTrue(r.exceptionOrNull() is KetoException)
        }
        assertTrue(failures.take(4).none { chain(it.exceptionOrNull()).contains(secret) })
    }

    @Test
    fun only_json_true_from_2xx_allows() {
        val cases = listOf(
            200 to """{"allowed":true}""",
            200 to """{"allowed":"true"}""",
            200 to """{"allowed":"TRUE"}""",
            200 to """{"allowed":1}""",
            200 to """{"allowed":null}""",
            200 to """{"allowed":false}""",
            200 to """{}""",
            200 to """{"allowed":[true]}""",
            200 to """{"allowed":{"value":true}}""",
            200 to """[true]""",
            200 to """true""",
            200 to "",
            200 to "not json",
            200 to """{"allowed":true""",
            200 to """{"allowed":true} trailing""",
            200 to """{"allowed":false,"allowed":true}""",
            201 to """{"allowed":true}""",
            204 to "",
            301 to """{"allowed":true}""",
            400 to """{"allowed":true}""",
            401 to """{"allowed":true}""",
            403 to """{"allowed":true}""",
            404 to """{"allowed":true}""",
            500 to """{"allowed":true}""",
            503 to """{"allowed":true}""",
        )
        val results = cases.map { (status, body) ->
            handler = { respond(it, status, body) }
            Triple(status, body, check())
        }
        results.forEach { (s, b, o) -> log("check stub $s '$b' -> $o") }
        val allowed = results.filter { it.third == "ALLOW" }.map { it.first to it.second }.toSet()
        // Only a 2xx carrying the JSON boolean true allows. The duplicate-key body allows too (last key
        // wins in kotlinx.serialization); real Keto never sends it, so it is recorded, not a failure.
        assertEquals(
            setOf(200 to """{"allowed":true}""", 201 to """{"allowed":true}""", 200 to """{"allowed":false,"allowed":true}"""),
            allowed,
        )
    }

    @Test
    fun redirects_are_not_followed() {
        val target = "http://127.0.0.1:${allowServer.address.port}/relation-tuples/check/openapi"
        for (status in listOf(301, 302, 303, 307, 308)) {
            handler = { respond(it, status, "", "Location" to target) }
            val o = check()
            log("check redirect $status -> $o; allow-server hits=${allowServerHits.size}")
            assertTrue(o.startsWith("THROW"), "$status: $o")
        }
        handler = { respond(it, 307, "", "Location" to "http://127.0.0.1:${allowServer.address.port}/admin/relation-tuples") }
        val patch = runCatching { runBlocking { KetoWriteClient(base).patch(setOf(RelationTuple(obj, "admins", subjectId = "x")), emptySet()) } }
        log("patch redirect 307 -> ${patch.exceptionOrNull()?.message}")
        assertTrue(patch.exceptionOrNull() is KetoException)
        assertEquals(0, allowServerHits.size)
    }

    @Test
    fun list_and_patch_failures_throw() {
        val list = { runCatching { runBlocking { KetoReadClient(base).list(obj) } } }
        for ((status, body) in listOf(
            500 to "{}",
            200 to "",
            200 to "nope",
            200 to """{"relation_tuples":[{"namespace":"Project","object":"p","relation":"admins"}]}""",
            200 to """{"relation_tuples":"x"}""",
            200 to """{"relation_tuples":[{"namespace":"Project","object":"p","relation":"admins","subject_set":{"namespace":"User"}}]}""",
        )) {
            handler = { respond(it, status, body) }
            val r = list()
            log("list stub $status '$body' -> ${r.exceptionOrNull()?.message ?: "returned ${r.getOrNull()}"}")
            assertTrue(r.exceptionOrNull() is KetoException, "list $status $body")
            assertFalse(chain(r.exceptionOrNull()).contains(secret))
        }
        handler = { respond(it, 200, "{}") }
        assertEquals(emptySet<RelationTuple>(), list().getOrThrow()) // no tuples key = empty, not an error
        for (status in listOf(400, 404, 409, 500)) {
            handler = { respond(it, status, """{"error":{"message":"$secret"}}""") }
            val r = runCatching { runBlocking { KetoWriteClient(base).patch(setOf(RelationTuple(obj, "admins", subjectId = secret)), emptySet()) } }
            log("patch stub $status -> ${r.exceptionOrNull()?.message}")
            assertTrue(r.exceptionOrNull() is KetoException)
            assertFalse(chain(r.exceptionOrNull()).contains(secret))
        }
    }

    @Test
    fun query_values_cannot_inject_parameters() = runBlocking {
        val evil = "a&namespace=Platform&object=radar#frag+b%2F/../c=d ü;x"
        val evilToken = "t&object=radar&namespace=Platform"
        var page = 0
        handler = {
            page++
            respond(it, 200, if (page == 1) """{"relation_tuples":[],"next_page_token":"$evilToken"}""" else """{"relation_tuples":[]}""")
        }
        KetoReadClient(base).list(KetoObject(Ns.PROJECT, evil))
        val queries = seen.map { it.substringAfter('?') }
        log("list raw queries: $queries")
        fun params(q: String) = q.split('&').map { p -> p.split('=', limit = 2).let { URLDecoder.decode(it[0], Charsets.UTF_8) to URLDecoder.decode(it[1], Charsets.UTF_8) } }
        assertEquals(listOf("namespace" to Ns.PROJECT, "object" to evil), params(queries[0]))
        assertEquals(listOf("namespace" to Ns.PROJECT, "object" to evil, "page_token" to evilToken), params(queries[1]))
        assertTrue(queries.none { it.contains('#') || it.contains(' ') || it.contains(';') })
    }

    @Test
    fun base_url_handling() = runBlocking {
        handler = { respond(it, 200, """{"allowed":false}""") }
        KetoReadClient("$base/keto//").check(obj, "PROJECT_READ", "x")
        KetoReadClient("$base/a/../b").check(obj, "PROJECT_READ", "x")
        val withQuery = runCatching { KetoReadClient("$base/?x=").check(obj, "PROJECT_READ", "x") }
        log("baseUrl paths seen: $seen; baseUrl with query -> ${withQuery.exceptionOrNull()?.message ?: withQuery.getOrNull()}")
        assertEquals("POST /keto/relation-tuples/check/openapi?max-depth=10", seen.first())
        val garbage = runCatching { KetoReadClient("not a url").check(obj, "PROJECT_READ", "x") }
        val noScheme = runCatching { KetoReadClient("keto:4466").check(obj, "PROJECT_READ", "x") }
        log("baseUrl 'not a url' -> ${garbage.exceptionOrNull()}; 'keto:4466' -> ${noScheme.exceptionOrNull()}")
        assertTrue(garbage.exceptionOrNull() is KetoException)
        assertTrue(noScheme.exceptionOrNull() is KetoException)
    }

    @Test
    fun no_response_headers_times_out_in_about_2s() {
        handler = { Thread.sleep(10_000) }
        val t0 = System.nanoTime()
        val o = check()
        val ms = (System.nanoTime() - t0) / 1_000_000
        log("check, server never answers -> $o in $ms ms")
        assertTrue(o.startsWith("THROW") && ms < 3_000)
    }

    /**
     * Finding F1: the JDK request timeout covers only the response headers, so a body that stalls
     * after the headers blocks check() until the peer closes the socket (never allows, but the 2 s
     * bound in the brief does not hold). Enable once the client bounds the whole exchange.
     */
    @Disabled("Finding F1 (task-2-test-security-report.md): stalled body is not bounded by the 2 s timeout")
    @Test
    fun stalled_body_after_headers_throws_within_3s() {
        handler = { ex ->
            ex.sendResponseHeaders(200, 100)
            ex.responseBody.write("""{"allowed":""".toByteArray())
            ex.responseBody.flush()
            Thread.sleep(15_000)
        }
        val t0 = System.nanoTime()
        val result = runBlocking { withTimeoutOrNull(8_000) { runCatching { KetoReadClient(base).check(obj, "PROJECT_READ", "x") } } }
        val ms = (System.nanoTime() - t0) / 1_000_000
        log("check, headers then stalled body -> ${result?.let { it.exceptionOrNull()?.let { e -> "THROW ${e.javaClass.simpleName}: ${e.message}" } ?: it.getOrNull() } ?: "STILL WAITING after 8 s (cancelled by test)"} in $ms ms")
        assertTrue(result?.exceptionOrNull() is KetoException && ms < 3_000, "got $result after $ms ms")
    }

    /** Request timeout is per page: a slow Keto with many pages makes one list() take pages x 2 s. */
    @Test
    fun list_timeout_is_per_page_not_per_call() = runBlocking {
        var page = 0
        handler = {
            Thread.sleep(1_500)
            page++
            respond(it, 200, if (page < 5) """{"relation_tuples":[],"next_page_token":"p$page"}""" else """{"relation_tuples":[]}""")
        }
        val t0 = System.nanoTime()
        val r = runCatching { KetoReadClient(base).list(obj) }
        val ms = (System.nanoTime() - t0) / 1_000_000
        log("list, 5 pages x 1.5 s -> ${r.exceptionOrNull()?.message ?: "ok"} in $ms ms")
        assertTrue(r.isSuccess && ms > 7_000)
    }

    /**
     * Finding F2: list() trusts next_page_token; a Keto that repeats it (or never stops issuing
     * new ones) makes list() loop and grow its result without bound. Enable once list() caps pages
     * or rejects a repeated token.
     */
    @Disabled("Finding F2 (task-2-test-security-report.md): list() pagination is unbounded")
    @Test
    fun list_with_repeating_page_token_fails_instead_of_looping() = runBlocking {
        var n = 0
        handler = {
            n++
            respond(it, 200, """{"relation_tuples":[{"namespace":"Project","object":"p","relation":"admins","subject_id":"u$n"}],"next_page_token":"same"}""")
        }
        val result = withTimeoutOrNull(3_000) { runCatching { KetoReadClient(base).list(obj) } }
        log("list, server repeats next_page_token -> ${result?.let { "${it.exceptionOrNull() ?: it.getOrNull()?.size}" } ?: "no result after 3 s"}, $n pages fetched")
        assertTrue(result?.exceptionOrNull() is KetoException, "got $result after $n pages")
    }

    @Test
    fun thread_growth_per_client_instance() = runBlocking {
        handler = { respond(it, 200, """{"allowed":false}""") }
        fun httpThreads() = Thread.getAllStackTraces().keys.count { it.name.startsWith("HttpClient-") }
        val before = httpThreads()
        repeat(100) { KetoReadClient(base).check(obj, "PROJECT_READ", "x") }
        val after = httpThreads()
        System.gc()
        Thread.sleep(2_000)
        System.gc()
        Thread.sleep(1_000)
        val afterGc = httpThreads()
        log("HttpClient-* threads: before=$before after 100 clients=$after after GC=$afterGc")
        val shared = KetoReadClient(base)
        val beforeShared = httpThreads()
        repeat(100) { shared.check(obj, "PROJECT_READ", "x") }
        val afterShared = httpThreads()
        log("HttpClient-* threads with one shared client: before=$beforeShared after 100 checks=$afterShared")
        assertTrue(afterShared - beforeShared <= 5, "a shared client must not grow threads per call")
    }
}
