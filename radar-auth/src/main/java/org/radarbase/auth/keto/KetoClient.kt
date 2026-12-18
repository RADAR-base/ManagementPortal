package org.radarbase.auth.keto

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.future.await
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Any Keto failure: non-2xx, I/O, timeout or malformed response. Never to be read as "allowed". */
class KetoException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

private val DEFAULT_CLIENT: HttpClient by lazy {
    val threads = AtomicInteger()
    HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(1))
        // bounded: the JDK default is an unbounded cached pool, which a stalled Keto grows without limit
        .executor(Executors.newFixedThreadPool(8) { r -> Thread(r, "keto-http-${threads.incrementAndGet()}").apply { isDaemon = true } })
        .build()
}

/**
 * Process-wide JDK client, created on first use. It reuses connections (Ktor CIO 2.3 opened one per
 * request, exhausting ephemeral ports under load). Keto clients never close a client injected into them.
 */
fun defaultKetoHttpClient(): HttpClient = DEFAULT_CLIENT

private val READ_TIMEOUT = Duration.ofSeconds(2)
private val WRITE_TIMEOUT = Duration.ofSeconds(10)

private fun query(vararg params: Pair<String, String>) = params.joinToString("&", "?") { (k, v) ->
    URLEncoder.encode(k, Charsets.UTF_8) + "=" + URLEncoder.encode(v, Charsets.UTF_8)
}

/** Runs one Keto call; maps every failure but cancellation to [KetoException]. Messages carry no ids. */
private suspend fun <T> HttpClient.keto(
    what: String,
    method: String,
    url: String,
    timeout: Duration,
    body: String? = null,
    parse: (String) -> T,
): T = try {
    val request = HttpRequest.newBuilder(URI.create(url)).timeout(timeout)
        .method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody())
    if (body != null) request.header("Content-Type", "application/json")
    // The JDK timeout stops at the response headers; this bounds the body read too.
    val response = withTimeoutOrNull(timeout.toMillis()) {
        sendAsync(request.build(), HttpResponse.BodyHandlers.ofString()).await()
    } ?: throw KetoException("Keto $what timed out")
    if (response.statusCode() !in 200..299) throw KetoException("Keto $what failed with HTTP ${response.statusCode()}")
    parse(response.body())
} catch (ex: KetoException) {
    throw ex
} catch (ex: java.util.concurrent.CancellationException) {
    throw ex
} catch (ex: Exception) {
    throw KetoException("Keto $what failed: ${ex.javaClass.simpleName}", ex)
}

private fun parseJson(text: String): JsonElement = try {
    Json.parseToJsonElement(text)
} catch (ex: Exception) {
    throw KetoException("Keto returned malformed JSON", ex)
}

private inline fun <T> malformed(block: () -> T): T = try {
    block()
} catch (ex: KetoException) {
    throw ex
} catch (ex: Exception) {
    throw KetoException("Keto returned an unexpected response", ex)
}

class KetoReadClient(
    baseUrl: String,
    private val httpClient: HttpClient = defaultKetoHttpClient(),
    private val requestTimeout: Duration = READ_TIMEOUT,
) {
    private val base = baseUrl.trimEnd('/')

    /** True only when Keto answers with the JSON boolean `true`. */
    suspend fun check(obj: KetoObject, permit: String, subjectId: String, maxDepth: Int = MAX_DEPTH): Boolean =
        check(obj, permit, maxDepth) { put("subject_id", subjectId) }

    /**
     * The objects among [objs] on which [subjectId] has [permit], checked at most
     * [CHECK_ALL_CONCURRENCY] at a time; any Keto error fails the whole call.
     */
    suspend fun checkAll(objs: Collection<KetoObject>, permit: String, subjectId: String): Set<KetoObject> {
        val limit = Semaphore(CHECK_ALL_CONCURRENCY)
        return coroutineScope {
            objs.distinct().map { o -> async { o.takeIf { limit.withPermit { check(it, permit, subjectId) } } } }
                .awaitAll()
                .filterNotNullTo(mutableSetOf())
        }
    }

    /**
     * Whether [obj]`#`[relation] reaches [subjectSet] (e.g. a stored `Subject:s#project@Project:p`).
     * A null [SubjectSet.relation] is sent as `""`, as tuples linking an object itself are written.
     */
    suspend fun check(obj: KetoObject, relation: String, subjectSet: SubjectSet, maxDepth: Int = MAX_DEPTH): Boolean =
        check(obj, relation, maxDepth) {
            put(
                "subject_set",
                buildJsonObject {
                    put("namespace", subjectSet.namespace)
                    put("object", subjectSet.id)
                    put("relation", subjectSet.relation ?: "")
                },
            )
        }

    private suspend fun check(obj: KetoObject, relation: String, maxDepth: Int, subject: JsonObjectBuilder.() -> Unit): Boolean {
        val body = buildJsonObject {
            put("namespace", obj.namespace)
            put("object", obj.id)
            put("relation", relation)
            subject()
        }
        return httpClient.keto(
            "check", "POST", "$base/relation-tuples/check/openapi" + query("max-depth" to maxDepth.toString()), requestTimeout, body.toString(),
        ) { text ->
            malformed {
                val allowed = parseJson(text).jsonObject["allowed"] as? JsonPrimitive
                when {
                    allowed == null || allowed.isString -> throw KetoException("Keto returned an unexpected response")
                    allowed.content == "true" -> true
                    allowed.content == "false" -> false
                    else -> throw KetoException("Keto returned an unexpected response")
                }
            }
        }
    }

    /** All tuples whose object is [obj], following `next_page_token`; a repeated token or [MAX_PAGES] pages is an error. */
    suspend fun list(obj: KetoObject): Set<RelationTuple> {
        val result = LinkedHashSet<RelationTuple>()
        val seen = HashSet<String>()
        var token: String? = null
        do {
            if (seen.size >= MAX_PAGES) throw KetoException("Keto list exceeded $MAX_PAGES pages")
            val page = httpClient.keto(
                "list", "GET",
                "$base/relation-tuples" + query(
                    *listOfNotNull("namespace" to obj.namespace, "object" to obj.id, token?.let { "page_token" to it }).toTypedArray(),
                ),
                requestTimeout,
            ) { text -> malformed { parseJson(text).jsonObject } }
            malformed {
                page["relation_tuples"]?.takeIf { it !is JsonNull }?.jsonArray?.forEach { result += tuple(it.jsonObject) }
                token = (page["next_page_token"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
            }
            token?.let { if (!seen.add(it)) throw KetoException("Keto list page token did not advance") }
        } while (token != null)
        return result
    }

    private fun tuple(o: JsonObject): RelationTuple {
        fun s(e: JsonObject, k: String) = e.getValue(k).jsonPrimitive.content
        val set = o["subject_set"]?.takeIf { it !is JsonNull }?.jsonObject
        return RelationTuple(
            KetoObject(s(o, "namespace"), s(o, "object")),
            s(o, "relation"),
            subjectId = if (set == null) s(o, "subject_id") else null,
            subjectSet = set?.let { SubjectSet(s(it, "namespace"), s(it, "object"), s(it, "relation").ifEmpty { null }) },
        )
    }

    companion object {
        /**
         * Depth requested on checks. A request can only LOWER the server's `limit.max_read_depth`
         * (default 5), never raise it, so the Keto server must be configured with a limit of at
         * least 6 (we use 10); the model's longest path is 5 hops.
         */
        const val MAX_DEPTH = 10

        /** Concurrent checks one [checkAll] call may have in flight. */
        const val CHECK_ALL_CONCURRENCY = 16

        private const val MAX_PAGES = 10_000
    }
}

class KetoWriteClient(
    baseUrl: String,
    private val httpClient: HttpClient = defaultKetoHttpClient(),
    private val requestTimeout: Duration = WRITE_TIMEOUT,
) {
    private val base = baseUrl.trimEnd('/')

    /**
     * Applies [delete] then [insert]. NOT atomic: the changes are sent in requests of at most
     * [CHUNK] each, ALL delete chunks first, so a partial failure is never more permissive than the
     * end state. Callers (e.g. the relay) must be idempotent and retry the whole patch on failure.
     * A tuple in both sets is refused, because Keto applies inserts before deletes within one request.
     */
    suspend fun patch(insert: Set<RelationTuple>, delete: Set<RelationTuple>) {
        require(insert.none { it in delete }) { "A tuple cannot be both inserted and deleted" }
        send("delete", delete)
        send("insert", insert)
    }

    private suspend fun send(action: String, tuples: Set<RelationTuple>) {
        for (chunk in tuples.chunked(CHUNK)) {
            val body = JsonArray(chunk.map { delta(action, it) })
            httpClient.keto(
                "patch", "PATCH", "$base/admin/relation-tuples", requestTimeout, body.toString(),
            ) { }
        }
    }

    private fun delta(action: String, t: RelationTuple) = buildJsonObject {
        put("action", action)
        put(
            "relation_tuple",
            buildJsonObject {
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
            },
        )
    }

    private companion object {
        const val CHUNK = 1000
    }
}
