package org.radarbase.management.keto

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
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
import org.radarbase.management.ManagementPortalTestApp
import org.radarbase.management.config.ManagementPortalProperties
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.junit.jupiter.SpringExtension
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.persistence.EntityManager

/** Real Postgres + real Keto: two relays on markers of one key must not leave a tuple a later change revoked. */
@ExtendWith(SpringExtension::class)
@SpringBootTest(classes = [ManagementPortalTestApp::class])
class KetoRelayPostgresRaceIntTest(
    @Autowired private val em: EntityManager,
    @Autowired private val queue: KetoSyncQueueRepository,
    @Autowired private val properties: ManagementPortalProperties,
    @Autowired transactionManager: PlatformTransactionManager,
) {
    private val template = TransactionTemplate(transactionManager)
    private val data = KetoTestData(em, template)
    private val read = KetoReadClient(keto.readUrl)
    private val write = KetoWriteClient(keto.writeUrl)

    @BeforeEach
    fun on() {
        properties.authorization.keto.writeUrl = "http://keto-write.invalid"
    }

    @AfterEach
    fun off() {
        properties.authorization.keto.writeUrl = null
    }

    private fun relay(loader: KetoFactsLoader) = KetoRelay(
        queue, loader, read, write, template, skipLocked = true,
        advisoryLock = { k -> em.createNativeQuery("select cast(pg_advisory_xact_lock(:k) as text)").setParameter("k", k).singleResult },
    )

    @Test
    fun concurrent_relays_on_one_key_never_leave_a_revoked_tuple() {
        val p = data.name("p")
        val login = data.name("adm")
        data.project(p)
        data.grant(login, RoleAuthority.PROJECT_ADMIN, project = p)
        val loaded = CountDownLatch(1)
        val revoked = CountDownLatch(1)
        // relay 1 reads "admin granted", then stalls until the revoke is committed and relay 2 has been started
        val slow = object : KetoFactsLoader(em) {
            override fun project(name: String) = super.project(name).also {
                if (name == p && loaded.count > 0) {
                    loaded.countDown()
                    revoked.await(10, TimeUnit.SECONDS)
                    Thread.sleep(1500)
                }
            }
        }
        val obj = KetoObject(Ns.PROJECT, p)
        runBlocking {
            val first = async(kotlinx.coroutines.Dispatchers.IO) { relay(slow).processBatch() }
            assertTrue(loaded.await(10, TimeUnit.SECONDS))
            data.revoke(login, RoleAuthority.PROJECT_ADMIN, project = p)
            val second = async(kotlinx.coroutines.Dispatchers.IO) { relay(KetoFactsLoader(em)).processBatch() }
            revoked.countDown()
            awaitAll(first, second)
            while (relay(KetoFactsLoader(em)).processBatch() > 0) { /* drain */ }
            assertEquals(emptySet<RelationTuple>(), read.list(obj).filter { it.relation == "admins" }.toSet())
        }
    }

    companion object {
        private val keto = KetoContainer().also { it.start() }
        private val postgres = GenericContainer("postgres:16-alpine")
            .withEnv("POSTGRES_PASSWORD", "test")
            .withExposedPorts(5432)
            .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*\\n", 2))
            .also { it.start() }

        @JvmStatic
        @DynamicPropertySource
        fun datasource(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url") { "jdbc:postgresql://${postgres.host}:${postgres.getMappedPort(5432)}/postgres" }
            registry.add("spring.datasource.username") { "postgres" }
            registry.add("spring.datasource.password") { "test" }
            registry.add("spring.datasource.driver-class-name") { "org.postgresql.Driver" }
            registry.add("spring.jpa.database-platform") { "org.hibernate.dialect.PostgreSQL10Dialect" }
            registry.add("spring.jpa.database") { "POSTGRESQL" }
        }

        @JvmStatic
        @AfterAll
        fun stop() {
            keto.stop()
            postgres.stop()
        }
    }
}
