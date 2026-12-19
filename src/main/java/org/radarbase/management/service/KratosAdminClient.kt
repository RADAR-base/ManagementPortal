package org.radarbase.management.service

import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** The two Kratos admin calls the registration webhooks need: does an identity exist, and delete it. */
class KratosAdminClient(private val adminUrl: String) {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()

    private fun uri(identityId: String) =
        URI.create("$adminUrl/admin/identities/" + URLEncoder.encode(identityId, Charsets.UTF_8).replace("+", "%20"))

    // blocks the request thread for at most 3s (the request timeout starts before the connect, which has 2s of its own); staying on that thread keeps the caller's transaction context
    private fun status(builder: HttpRequest.Builder): Int =
        http.send(builder.timeout(Duration.ofSeconds(3)).build(), HttpResponse.BodyHandlers.discarding()).statusCode()

    /** True when Kratos knows the identity, false on 404; any other answer is an [IOException]. */
    fun identityExists(identityId: String): Boolean =
        when (val code = status(HttpRequest.newBuilder(uri(identityId)).GET())) {
            200 -> true
            404 -> false
            else -> throw IOException("Kratos admin answered $code when looking up an identity")
        }

    /** Deletes the identity; one that is already gone counts as deleted. */
    fun deleteIdentity(identityId: String) {
        val code = status(HttpRequest.newBuilder(uri(identityId)).DELETE())
        if (code !in 200..299 && code != 404) throw IOException("Kratos admin answered $code when deleting an identity")
    }
}
