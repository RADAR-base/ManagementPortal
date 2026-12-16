package org.radarbase.auth.authorization

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.delay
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
        assertTrue((System.nanoTime() - start) / 1_000_000 < 500)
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
    }

    private fun awaitLog(marker: String): String {
        val deadline = System.nanoTime() + 3_000_000_000
        while (System.nanoTime() < deadline) {
            synchronized(appender.list) { appender.list.toList() }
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
