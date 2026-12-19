package org.radarbase.management.keto

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.data.jpa.repository.Query
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import java.sql.DriverManager

/** HSQLDB cannot run `for update skip locked`, so the relay's claim query is proved here on real Postgres. */
class KetoSkipLockedPostgresIntTest {
    @Test
    fun two_relays_claim_disjoint_rows() {
        val sql = KetoSyncQueueRepository::class.java
            .getMethod("claimSkippingLocked", Int::class.javaPrimitiveType, Collection::class.java)
            .getAnnotation(Query::class.java).value
            .replace(":limit", "2").replace("(:skip)", "(-1)")
        assertTrue(sql.contains("skip locked"))

        val url = "jdbc:postgresql://${postgres.host}:${postgres.getMappedPort(5432)}/postgres"
        DriverManager.getConnection(url, "postgres", "test").use { setup ->
            setup.createStatement().use {
                it.execute(
                    "create table keto_sync_queue (id bigserial primary key, entity_type varchar(16) not null, " +
                        "entity_key varchar(255) not null, previous_key varchar(255), created_at timestamp not null default now(), " +
                        "attempts int not null default 0, last_error varchar(4000), processed_at timestamp)",
                )
                it.execute("insert into keto_sync_queue (entity_type, entity_key) select 'PROJECT', 'p' || g from generate_series(1, 4) g")
            }
        }
        fun claim(c: java.sql.Connection): List<Long> =
            c.createStatement().use { st -> st.executeQuery(sql).use { rs -> generateSequence { if (rs.next()) rs.getLong("id") else null }.toList() } }

        DriverManager.getConnection(url, "postgres", "test").use { a ->
            DriverManager.getConnection(url, "postgres", "test").use { b ->
                a.autoCommit = false
                b.autoCommit = false
                val first = claim(a)
                val second = claim(b) // would block, or repeat the first rows, without skip locked
                assertEquals(2, first.size)
                assertEquals(2, second.size)
                assertTrue(first.intersect(second.toSet()).isEmpty(), "claims overlap: $first vs $second")
                a.rollback()
                b.rollback()
            }
        }
    }

    companion object {
        private val postgres = GenericContainer("postgres:16-alpine")
            .withEnv("POSTGRES_PASSWORD", "test")
            .withExposedPorts(5432)
            .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*\\n", 2))
            .also { it.start() }

        @JvmStatic
        @AfterAll
        fun stop() = postgres.stop()
    }
}
