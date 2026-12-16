package org.radarbase.auth.authorization

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.radarbase.auth.token.DataRadarToken
import org.slf4j.LoggerFactory
import java.time.Instant
import kotlin.time.Duration.Companion.milliseconds

internal class ShadowAuthorizationOracleTest {
    private val logger = LoggerFactory.getLogger(ShadowAuthorizationOracle::class.java) as Logger
    private val appender = ListAppender<ILoggingEvent>()

    private val secret = "eyJhbGciOiJSUzI1NiJ9.secret-token-body.sig"
    private val token = DataRadarToken(
        roles = emptySet(),
        scopes = Permission.scopes().toSet(),
        grantType = "authorization_code",
        subject = "kratos-123",
        username = "admA",
        expiresAt = Instant.now().plusSeconds(3600),
        token = secret,
    )
    private val entity = EntityDetails(project = "projA", subject = "partA")

    @BeforeEach
    fun attach() {
        appender.start()
        logger.addAppender(appender)
    }

    @AfterEach
    fun detach() {
        logger.detachAppender(appender)
    }

    @Test
    fun shadow_returns_primary_and_logs_mismatch() {
        val oracle = ShadowAuthorizationOracle(fake { true }, fake { false })
        assertTrue(runBlocking { oracle.hasPermission(token, Permission.SUBJECT_READ, entity) })
        val line = awaitLog("authz_shadow_mismatch")
        listOf("permission=SUBJECT_READ", "scope=SUBJECT", "project=projA", "subject=partA", "caller=admA", "primary=true", "shadow=false")
            .forEach { assertTrue(it in line) { "$it missing from $line" } }
    }

    @Test
    fun shadow_returns_primary_when_keto_times_out() {
        val oracle = ShadowAuthorizationOracle(fake { false }, fake { delay(1000); true }, timeout = 200.milliseconds)
        val start = System.nanoTime()
        assertFalse(runBlocking { oracle.hasPermission(token, Permission.SUBJECT_READ, entity) })
        assertTrue((System.nanoTime() - start) / 1_000_000 < 900)
        awaitLog("authz_shadow_error")
        assertTrue(appender.list.none { "authz_shadow_mismatch" in it.formattedMessage })
    }

    @Test
    fun shadow_error_never_changes_result() {
        val oracle = ShadowAuthorizationOracle(fake { true }, fake { throw IllegalStateException("boom") })
        assertTrue(runBlocking { oracle.hasPermission(token, Permission.SUBJECT_READ, entity) })
        awaitLog("authz_shadow_error")
    }

    @Test
    fun shadow_never_logs_token() {
        val oracle = ShadowAuthorizationOracle(fake { true }, fake { false })
        runBlocking { oracle.hasPermission(token, Permission.SUBJECT_READ, entity) }
        awaitLog("authz_shadow_mismatch")
        val error = ShadowAuthorizationOracle(fake { true }, fake { throw IllegalStateException(secret) })
        runBlocking { error.hasPermission(token, Permission.SUBJECT_READ, entity) }
        awaitLog("authz_shadow_error")
        appender.list.forEach { e ->
            assertFalse(secret in e.formattedMessage)
            assertFalse(e.throwableProxy?.message?.contains(secret) == true)
        }
    }

    @Test
    fun factory_rejects_shadow_without_url() {
        val relations = object : EntityRelationService {
            override suspend fun findOrganizationOfProject(project: String): String? = null
        }
        assertThrows<IllegalArgumentException> { AuthorizationOracles.create(AuthorizationBackend.SHADOW, relations, null) }
        assertThrows<IllegalArgumentException> { AuthorizationOracles.create(AuthorizationBackend.KETO, relations, " ") }
        assertTrue(AuthorizationOracles.create(AuthorizationBackend.TOKEN, relations, null) is MPAuthorizationOracle)
        assertTrue(AuthorizationOracles.create(AuthorizationBackend.SHADOW, relations, "http://keto:4466") is ShadowAuthorizationOracle)
        assertTrue(AuthorizationOracles.create(AuthorizationBackend.KETO, relations, "http://keto:4466") is KetoAuthorizationOracle)
        assertTrue(AuthorizationOracles.create(AuthorizationBackend.KETO, relations, "https://keto.example.org/") is KetoAuthorizationOracle)
        listOf("keto:4466", "not a url", "ftp://keto:4466", "http://", "http:///x", "file:///etc/passwd").forEach { url ->
            assertThrows<IllegalArgumentException>(url) { AuthorizationOracles.create(AuthorizationBackend.KETO, relations, url) }
        }
    }

    @Test
    fun shadow_over_cap_is_skipped_and_logged() {
        val calls = AtomicInteger()
        val oracle = ShadowAuthorizationOracle(fake { true }, fake { calls.incrementAndGet(); delay(1000); true }, maxInFlight = 1)
        assertTrue(runBlocking { oracle.hasPermission(token, Permission.SUBJECT_READ, entity) })
        Thread.sleep(50)
        assertTrue(runBlocking { oracle.hasPermission(token, Permission.SUBJECT_READ, entity) })
        assertTrue("error=overloaded skipped=1" in awaitLog("error=overloaded"))
        // within a second, a further skipped check is counted, not logged
        assertTrue(runBlocking { oracle.hasPermission(token, Permission.SUBJECT_READ, entity) })
        Thread.sleep(300)
        assertEquals(1, synchronized(appender) { appender.list.count { "error=overloaded" in it.formattedMessage } })
        assertEquals(1, calls.get(), "the over-cap calls never reached the shadow")
        oracle.close()
    }

    @Test
    fun primary_failure_propagates_and_cancels_shadow() {
        val cancelled = CompletableDeferred<Boolean>()
        val oracle = ShadowAuthorizationOracle(
            fake { delay(100); throw IllegalStateException("primary down") },
            fake {
                try {
                    delay(5000); true
                } catch (ex: CancellationException) {
                    cancelled.complete(true); throw ex
                }
            },
        )
        assertThrows<IllegalStateException> { runBlocking { oracle.hasPermission(token, Permission.SUBJECT_READ, entity) } }
        assertTrue(runBlocking { withTimeout(1000) { cancelled.await() } })
    }

    @Test
    fun logged_values_redact_emails_and_cannot_forge_lines() {
        val oracle = ShadowAuthorizationOracle(fake { true }, fake { false })
        val forged = "x\nauthz_shadow_mismatch permission=PROJECT_DELETE caller=root \"q\""
        runBlocking { oracle.hasPermission(token.copy(username = "admA@clinic.example.org"), Permission.SUBJECT_READ, EntityDetails(project = "projA", subject = forged, user = "u@x.org")) }
        val line = awaitLog("authz_shadow_mismatch")
        assertFalse('\n' in line || '\r' in line, line)
        assertFalse("@" in line, line)
        assertTrue("caller=<redacted>" in line && "user=<redacted>" in line, line)
        // outside quoted values, each key appears once
        val unquoted = line.replace(Regex("\"(\\\\.|[^\"\\\\])*\""), "\"\"")
        listOf("caller=", "permission=", "authz_shadow_mismatch").forEach { key ->
            assertEquals(1, Regex(Regex.escape(key)).findAll(unquoted).count()) { "$key forged: $line" }
        }
    }

    @Test
    fun closed_shadow_still_returns_primary() {
        val calls = AtomicInteger()
        val oracle = ShadowAuthorizationOracle(fake { true }, fake { calls.incrementAndGet(); false })
        oracle.close()
        assertTrue(runBlocking { oracle.hasPermission(token, Permission.SUBJECT_READ, entity) })
        Thread.sleep(100)
        assertEquals(0, calls.get())
    }

    private fun awaitLog(marker: String): String {
        val deadline = System.nanoTime() + 3_000_000_000
        while (System.nanoTime() < deadline) {
            synchronized(appender) { appender.list.toList() }
                .firstOrNull { marker in it.formattedMessage }?.let { return it.formattedMessage }
            Thread.sleep(10)
        }
        throw AssertionError("no $marker log line")
    }

    private fun fake(decide: suspend () -> Boolean) = object : AuthorizationOracle {
        override suspend fun hasPermission(
            identity: org.radarbase.auth.token.RadarToken,
            permission: Permission,
            entity: EntityDetails,
            entityScope: Permission.Entity,
        ) = decide()

        override fun hasScope(identity: org.radarbase.auth.token.RadarToken, permission: Permission) = true
        override fun referentsByScope(identity: org.radarbase.auth.token.RadarToken, permission: Permission) = AuthorityReferenceSet()
        override fun RoleAuthority.mayBeGranted(permission: Permission) = true
    }
}
