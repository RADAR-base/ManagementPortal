package org.radarbase.auth.keto

import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.Transferable
import org.testcontainers.utility.DockerImageName
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * Keto v26.2.0 with an in-memory store and `limit.max_read_depth` 10, loaded with [oplResource]
 * (default: the committed `/keto/radar.opl.ts`). Bad OPL still starts Keto with zero namespaces,
 * so [containerIsStarted] asserts exactly [namespaces] loaded.
 *
 * WARNING: with the in-memory DSN, a write that the client cancels (e.g. by timeout) can wipe
 * Keto's data ("Unable to locate the table"); give such tests their own container.
 */
class KetoContainer(
    oplResource: String = "/keto/radar.opl.ts",
    private val namespaces: Set<String> = NAMESPACES,
    /** OPL appended to [oplResource], e.g. a namespace another writer owns. */
    extraOpl: String = "",
) : GenericContainer<KetoContainer>(DockerImageName.parse("oryd/keto:v26.2.0")) {
    init {
        val config = """
            dsn: memory
            limit:
              max_read_depth: 10
            namespaces:
              location: file:///etc/keto/radar.opl.ts
            serve:
              read: {host: 0.0.0.0, port: 4466}
              write: {host: 0.0.0.0, port: 4467}
        """.trimIndent()
        val opl = KetoContainer::class.java.getResourceAsStream(oplResource)!!.use { it.readBytes() } +
            "\n$extraOpl\n".toByteArray()
        withCopyToContainer(Transferable.of(opl, 420), "/etc/keto/radar.opl.ts")
        withCopyToContainer(Transferable.of(config.toByteArray(), 420), "/etc/keto/keto.yml")
        withCommand("serve", "-c", "/etc/keto/keto.yml")
        withExposedPorts(4466, 4467)
        waitingFor(Wait.forHttp("/health/ready").forPort(4466).withStartupTimeout(Duration.ofSeconds(60)))
    }

    val readUrl: String get() = "http://$host:${getMappedPort(4466)}"
    val writeUrl: String get() = "http://$host:${getMappedPort(4467)}"

    override fun containerIsStarted(containerInfo: com.github.dockerjava.api.command.InspectContainerResponse) {
        val response = HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI.create("$readUrl/namespaces")).timeout(Duration.ofSeconds(10)).build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        val loaded = Regex("\"name\"\\s*:\\s*\"([^\"]+)\"").findAll(response.body()).map { it.groupValues[1] }.toSet()
        check(response.statusCode() == 200 && loaded == namespaces) { "Keto OPL not loaded; namespaces=$loaded" }
    }

    companion object {
        val NAMESPACES = setOf(Ns.USER, Ns.PLATFORM, Ns.ORGANIZATION, Ns.PROJECT, Ns.SUBJECT, Ns.SOURCE)
    }
}
