package org.radarbase.auth.authorization

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import org.radarbase.auth.token.RadarToken
import org.slf4j.LoggerFactory
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Returns [primary]'s decisions. Each [hasPermission] also starts [shadow] in the background and
 * logs `authz_shadow_mismatch` when it disagrees, or `authz_shadow_error` when it fails, has not
 * answered within [timeout] of the call (`error=timeout`) or [maxInFlight] shadow checks are
 * already running (`error=overloaded`, no shadow call; at most one such line a second, with the
 * number of `skipped` checks since the last, so a spike does not log on every request thread).
 * The caller never waits for the shadow.
 *
 * A shadow check holds its slot until it really ends (at most [HARD_LIMIT]), not just until
 * [timeout]: so at most [maxInFlight] shadow requests are ever outstanding, also against a stalled
 * Keto. Shadow work runs on two own daemon threads; [close] stops it. Logs carry ids only.
 */
class ShadowAuthorizationOracle(
    private val primary: AuthorizationOracle,
    private val shadow: AuthorizationOracle,
    private val timeout: Duration = 200.milliseconds,
    maxInFlight: Int = 64,
) : AuthorizationOracle, AutoCloseable {
    private val permits = Semaphore(maxInFlight)
    private val executor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "authz-shadow-${THREADS.incrementAndGet()}").apply { isDaemon = true }
    }
    private val scope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher() + CoroutineName("authz-shadow"))
    private val skipped = AtomicInteger()
    private val overloadLoggedAt = AtomicLong(System.nanoTime() - OVERLOAD_LOG_INTERVAL_NANOS)

    override suspend fun hasPermission(
        identity: RadarToken,
        permission: Permission,
        entity: EntityDetails,
        entityScope: Permission.Entity,
    ): Boolean {
        val started = TimeSource.Monotonic.markNow()
        // EntityDetails is mutable (MPAuthorizationOracle fills in the organization): give each its own copy
        val logged = entity.copy()
        fun log(marker: String, decision: Boolean, outcome: String) = logger.warn(
            "$marker permission={} scope={} organization={} project={} subject={} source={} user={} caller={} primary={} $outcome",
            permission.name, entityScope, logValue(logged.organization), logValue(logged.project), logValue(logged.subject),
            logValue(logged.source), logValue(logged.user), logValue(identity.ketoSubjectId()), decision,
        )

        if (!scope.isActive) return primary.hasPermission(identity, permission, entity, entityScope)
        if (!permits.tryAcquire()) {
            val decision = primary.hasPermission(identity, permission, entity, entityScope)
            skipped.incrementAndGet()
            val last = overloadLoggedAt.get()
            val now = System.nanoTime()
            if (now - last >= OVERLOAD_LOG_INTERVAL_NANOS && overloadLoggedAt.compareAndSet(last, now)) {
                log("authz_shadow_error", decision, "error=overloaded skipped=${skipped.getAndSet(0)}")
            }
            return decision
        }
        val shadowDecision = scope.async {
            withTimeout(HARD_LIMIT) { shadow.hasPermission(identity, permission, entity.copy(), entityScope) }
        }
        shadowDecision.invokeOnCompletion { permits.release() }
        val decision = try {
            primary.hasPermission(identity, permission, entity, entityScope)
        } catch (ex: Throwable) {
            shadowDecision.cancel()
            throw ex
        }
        scope.launch {
            val other = try {
                // the timeout counts from the call, so time queued for a shadow thread is included
                withTimeout(timeout - started.elapsedNow()) { shadowDecision.await() }
            } catch (ex: TimeoutCancellationException) {
                log("authz_shadow_error", decision, "error=timeout")
                return@launch
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                // exception type only: a message could carry anything
                log("authz_shadow_error", decision, "error=${ex.javaClass.simpleName}")
                return@launch
            }
            if (other != decision) log("authz_shadow_mismatch", decision, "shadow=$other")
        }
        return decision
    }

    /** Cancels running shadow checks and stops the shadow threads; decisions keep coming from [primary]. */
    override fun close() {
        scope.cancel()
        executor.shutdown()
    }

    override fun hasScope(identity: RadarToken, permission: Permission) = primary.hasScope(identity, permission)

    override fun referentsByScope(identity: RadarToken, permission: Permission) = primary.referentsByScope(identity, permission)

    override fun Collection<RoleAuthority>.mayBeGranted(permission: Permission) = with(primary) { mayBeGranted(permission) }

    override fun RoleAuthority.mayBeGranted(permission: Permission) = with(primary) { mayBeGranted(permission) }

    companion object {
        private val logger = LoggerFactory.getLogger(ShadowAuthorizationOracle::class.java)
        private val THREADS = AtomicInteger()
        private const val OVERLOAD_LOG_INTERVAL_NANOS = 1_000_000_000L

        /** Upper bound on one shadow check (a Keto check gives up after 2 s per request). */
        val HARD_LIMIT = 5.seconds
    }
}
