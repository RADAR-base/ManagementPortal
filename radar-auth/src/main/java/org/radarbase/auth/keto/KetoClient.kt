package org.radarbase.auth.keto

import kotlinx.coroutines.future.await
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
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

/** Any Keto failure: non-2xx, I/O, timeout or malformed response. Never to be read as "allowed". */
class KetoException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** JDK client: reuses connections (Ktor CIO 2.3 opened one per request, exhausting ephemeral ports under load). */
fun defaultKetoHttpClient(): HttpClient = HttpClient.newBuilder()
    .version(HttpClient.Version.HTTP_1_1)
    .connectTimeout(Duration.ofSeconds(1))
    .build()

private val REQUEST_TIMEOUT = Duration.ofSeconds(2)

private fun query(vararg params: Pair<String, String>) = params.joinToString("&", "?") { (k, v) ->
    URLEncoder.encode(k, Charsets.UTF_8) + "=" + URLEncoder.encode(v, Charsets.UTF_8)
}

/** Runs one Keto call; maps every failure but cancellation to [KetoException]. Messages carry no ids. */
private suspend fun <T> HttpClient.keto(
    what: String,
    method: String,
    url: String,
    body: String? = null,
    parse: (String) -> T,
): T = try {
    val request = HttpRequest.newBuilder(URI.create(url)).timeout(REQUEST_TIMEOUT)
        .method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody())
    if (body != null) request.header("Content-Type", "application/json")
    val response = sendAsync(request.build(), HttpResponse.BodyHandlers.ofString()).await()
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
) {
    private val base = baseUrl.trimEnd('/')

    /** True only when Keto answers with the JSON boolean `true`. */
    suspend fun check(obj: KetoObject, permit: String, subjectId: String, maxDepth: Int = MAX_DEPTH): Boolean {
        val body = buildJsonObject {
            put("namespace", obj.namespace)
            put("object", obj.id)
            put("relation", permit)
            put("subject_id", subjectId)
        }
        return httpClient.keto(
            "check", "POST", "$base/relation-tuples/check/openapi" + query("max-depth" to maxDepth.toString()), body.toString(),
        ) { text ->
            malformed { (parseJson(text).jsonObject["allowed"] as? JsonPrimitive)?.let { !it.isString && it.content == "true" } == true }
        }
    }

    /** All tuples whose object is [obj], following `next_page_token`. */
    suspend fun list(obj: KetoObject): Set<RelationTuple> {
        val result = LinkedHashSet<RelationTuple>()
        var token: String? = null
        do {
            val page = httpClient.keto(
                "list", "GET",
                "$base/relation-tuples" + query(
                    *listOfNotNull("namespace" to obj.namespace, "object" to obj.id, token?.let { "page_token" to it }).toTypedArray(),
                ),
            ) { text -> malformed { parseJson(text).jsonObject } }
            malformed {
                page["relation_tuples"]?.takeIf { it !is JsonNull }?.jsonArray?.forEach { result += tuple(it.jsonObject) }
                token = (page["next_page_token"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
            }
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
        /** The model's longest path is 5 hops; Keto's default read depth is lower. */
        const val MAX_DEPTH = 10
    }
}

class KetoWriteClient(
    baseUrl: String,
    private val httpClient: HttpClient = defaultKetoHttpClient(),
) {
    private val base = baseUrl.trimEnd('/')

    /** Applies deletes and inserts in one transaction; does nothing when both are empty. */
    suspend fun patch(insert: Set<RelationTuple>, delete: Set<RelationTuple>) {
        if (insert.isEmpty() && delete.isEmpty()) return
        val body = JsonArray(
            delete.map { delta("delete", it) } + insert.map { delta("insert", it) },
        )
        httpClient.keto(
            "patch", "PATCH", "$base/admin/relation-tuples", body.toString(),
        ) { }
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
}
