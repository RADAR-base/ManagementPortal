package org.radarbase.management.keto

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.radarbase.auth.keto.KetoObject
import org.radarbase.auth.keto.KetoReadClient
import org.radarbase.auth.keto.KetoTupleProjector
import org.radarbase.auth.keto.KetoWriteClient
import org.radarbase.auth.keto.Ns
import org.radarbase.auth.keto.RelationTuple
import org.radarbase.management.keto.KetoEntityType.ORGANIZATION
import org.radarbase.management.keto.KetoEntityType.PLATFORM
import org.radarbase.management.keto.KetoEntityType.PROJECT
import org.radarbase.management.keto.KetoEntityType.SOURCE
import org.radarbase.management.keto.KetoEntityType.SUBJECT
import org.radarbase.management.keto.KetoEntityType.USER
import org.slf4j.LoggerFactory
import org.springframework.transaction.support.TransactionOperations
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.min

/**
 * Applies queued markers to Keto. For each marker the desired tuples of the entity's objects (the
 * projector over MP's current data, or none when the entity is gone) are compared with what Keto
 * lists for those objects, and the difference is patched. Per-object diffs are idempotent, so a
 * crash or a partial write ([KetoWriteClient] is not atomic across chunks) is repaired by retrying.
 * Only tuples whose (namespace, relation) is in [owned] are read, written or deleted.
 *
 * [skipLocked] claims rows with `FOR UPDATE SKIP LOCKED` (Postgres) so concurrent MP instances take
 * disjoint markers; pass false only on databases without it (HSQLDB in tests).
 */
class KetoRelay(
    private val queue: KetoSyncQueueRepository,
    private val loader: KetoFactsLoader,
    private val read: KetoReadClient,
    private val write: KetoWriteClient,
    private val tx: TransactionOperations,
    private val owned: Set<Pair<String, String>> = DEFAULT_OWNED,
    private val skipLocked: Boolean = true,
    /** Postgres `pg_advisory_xact_lock` on the given key; null falls back to in-JVM locks (HSQLDB). */
    private val advisoryLock: ((Long) -> Unit)? = null,
) {
    /** Earliest next attempt of failing markers, per marker id. Lost on restart, which only retries sooner. */
    private val retryAt = ConcurrentHashMap<Long, Instant>()

    private class Claim(val id: Long, val type: KetoEntityType, val key: String, val previous: String?)

    /**
     * Claims up to [limit] unprocessed markers in a short transaction, then processes each marker in its
     * own transaction, serialized per entity. No queue row lock is held across Keto calls, so a failing
     * marker costs only itself an attempt. Two instances may claim the same marker; the per-entity lock
     * and the processed check make the second one a no-op. Returns how many markers succeeded.
     */
    suspend fun processBatch(limit: Int = 100): Int = withContext(Dispatchers.IO) {
        val now = Instant.now()
        retryAt.values.removeIf { it <= now }
        val skip = retryAt.keys.ifEmpty { setOf(-1L) }
        val batch = tx.execute {
            (if (skipLocked) queue.claimSkippingLocked(limit, skip) else queue.claim(limit, skip))
                .map { Claim(it.id!!, it.entityType, it.entityKey, it.previousKey) }
        }.orEmpty()
        var done = 0
        for (m in batch) {
            try {
                serialized(m.type, m.key) {
                    val marker = queue.findById(m.id).orElse(null)
                    if (marker != null && marker.processedAt == null) {
                        runBlocking { reconcile(derive(m.type, m.key, m.previous) + dependents(m)) }
                        marker.processedAt = Instant.now()
                        marker.lastError = null
                    }
                }
                retryAt.remove(m.id)
                done++
            } catch (ex: Exception) {
                if (ex is kotlinx.coroutines.CancellationException) throw ex
                recordFailure(m, ex)
            }
        }
        done
    }

    private fun recordFailure(m: Claim, ex: Exception) {
        val attempts = tx.execute {
            queue.findById(m.id).orElse(null)?.also {
                it.attempts++
                it.lastError = "${ex.javaClass.simpleName}: ${ex.message}".take(MAX_ERROR)
            }?.attempts
        } ?: 1
        retryAt[m.id] = Instant.now().plusSeconds(min(1L shl min(attempts, 30), MAX_BACKOFF_SECONDS))
        log.warn("keto_sync_failed marker={} type={} key={} attempts={} error={}", m.id, m.type, m.key, attempts, ex.javaClass.simpleName)
    }

    /** Runs [block] in its own transaction while holding the lock of this one entity, here and in other instances. */
    private fun <T> serialized(type: KetoEntityType, key: String, block: () -> T): T {
        val name = "$type:$key"
        if (advisoryLock != null) return tx.execute { advisoryLock.invoke(name.hashCode().toLong()); block() }!!
        // shortcut: striped in-JVM locks only serialize one JVM, which is all HSQLDB (tests) can have
        return JVM_LOCKS[Math.floorMod(name.hashCode(), JVM_LOCKS.size)].withLock { tx.execute { block() }!! }
    }

    /** Re-reconciles every entity in MP, fixing drift; returns the number of tuples written or deleted. */
    suspend fun resyncAll(): Int = resync().changed

    class ResyncResult(val changed: Int, val failed: Int)

    suspend fun resync(): ResyncResult = withContext(Dispatchers.IO) {
        val all = buildList<Triple<KetoEntityType, String, String?>> {
            add(Triple(PLATFORM, KetoSyncMarkers.PLATFORM_KEY, null))
            loader.organizationNames().forEach { add(Triple(ORGANIZATION, it, null)) }
            loader.projectNames().forEach { add(Triple(PROJECT, it, null)) }
            loader.userLogins().forEach { add(Triple(USER, it, null)) }
            loader.subjectLogins().forEach { add(Triple(SUBJECT, it, null)) }
            loader.sourceIds().forEach { add(Triple(SOURCE, it, null)) }
            loader.deletedSources().forEach { (id, name) -> add(Triple(SOURCE, id, name)) }
        }
        var changed = 0
        var failed = 0
        for ((type, key, previous) in all) {
            try {
                changed += serialized(type, key) { runBlocking { reconcile(derive(type, key, previous)) } }
            } catch (ex: Exception) {
                if (ex is kotlinx.coroutines.CancellationException) throw ex
                failed++
                log.warn("keto_resync_failed type={} key={} error={}", type, key, ex.javaClass.simpleName)
            }
        }
        loader.sourceIdsWithUuidShapedNames().forEach { log.warn("keto_source_name_uuid_shaped source={}", it) }
        log.info("keto_resync drifted={}", changed)
        ResyncResult(changed, failed)
    }

    /** Deletes processed markers older than [days]; failed or pending ones are never touched. */
    fun purgeProcessed(days: Long = 7): Int =
        tx.execute { queue.deleteProcessedBefore(Instant.now().minusSeconds(days * 86_400)) } ?: 0

    /** The desired tuples for each Keto object this entity owns; an entity that is gone owns none. */
    private fun derive(type: KetoEntityType, key: String, previous: String?): Map<KetoObject, Set<RelationTuple>> {
        val plan = HashMap<KetoObject, Set<RelationTuple>>()
        fun put(namespace: String, tuples: Set<RelationTuple>?, id: String = key) {
            val obj = KetoObject(namespace, id)
            plan[obj] = tuples.orEmpty().filterTo(HashSet()) { it.obj == obj }
        }
        when (type) {
            ORGANIZATION -> put(Ns.ORGANIZATION, loader.organization(key)?.let(KetoTupleProjector::tuples))
            PROJECT -> put(Ns.PROJECT, loader.project(key)?.let(KetoTupleProjector::tuples))
            SUBJECT -> put(Ns.SUBJECT, loader.subject(key)?.let(KetoTupleProjector::tuples))
            USER -> put(Ns.USER, loader.user(key)?.let(KetoTupleProjector::tuples))
            PLATFORM -> plan[KetoObject.PLATFORM] = KetoTupleProjector.tuples(loader.platform()).filterTo(HashSet()) { it.obj == KetoObject.PLATFORM }
            SOURCE -> {
                val facts = loader.source(key)
                val tuples = facts?.let(KetoTupleProjector::tuples).orEmpty()
                for (obj in listOfNotNull(KetoObject.sourceById(key), facts?.let { KetoObject.sourceByName(it.sourceName) }, previous?.let(KetoObject::sourceByName))) {
                    plan[obj] = tuples.filterTo(HashSet()) { it.obj == obj }
                }
            }
        }
        // a renamed organization or project leaves its old object behind
        if (previous != null && previous != key && type in setOf(ORGANIZATION, PROJECT)) {
            put(if (type == ORGANIZATION) Ns.ORGANIZATION else Ns.PROJECT, null, previous)
        }
        return plan
    }

    /** Entities whose tuples point at a renamed organization or project: re-derive them against the new name. */
    private fun dependents(marker: Claim): Map<KetoObject, Set<RelationTuple>> {
        val previous = marker.previous
        if (previous == null || previous == marker.key) return emptyMap()
        val key = marker.key
        val refs: List<Pair<KetoEntityType, String>> = when (marker.type) {
            ORGANIZATION -> loader.projectsOfOrganization(key).map { PROJECT to it } +
                loader.loginsWithRoleInOrganization(key).map { USER to it }
            PROJECT -> loader.loginsWithRoleInProject(key).flatMap { listOf(USER to it, SUBJECT to it) } +
                loader.sourcesOfProject(key).map { SOURCE to it } +
                listOfNotNull(loader.project(key)?.organization?.let { ORGANIZATION to it })
            else -> emptyList()
        }
        return refs.fold(HashMap()) { acc, (t, k) -> acc.also { it.putAll(derive(t, k, null)) } }
    }

    /** Patches Keto so each object's owned tuples equal the desired ones; returns the number of tuples changed. */
    private suspend fun reconcile(plan: Map<KetoObject, Set<RelationTuple>>): Int {
        val insert = HashSet<RelationTuple>()
        val delete = HashSet<RelationTuple>()
        for ((obj, wanted) in plan) {
            val desired = wanted.filterTo(HashSet(), ::isOwned)
            val current = read.list(obj).filterTo(HashSet(), ::isOwned)
            insert += desired - current
            delete += current - desired
        }
        if (insert.isEmpty() && delete.isEmpty()) return 0
        write.patch(insert, delete)
        return insert.size + delete.size
    }

    /** MP writes the tuple's relation and its subject is a user or an MP object; other writers' subject sets are left alone. */
    private fun isOwned(t: RelationTuple) =
        (t.obj.namespace to t.relation) in owned && t.subjectSet?.let { it.namespace in MP_NAMESPACES } != false

    companion object {
        /** Namespaces MP writes; a subject set in any other namespace belongs to another writer. */
        val MP_NAMESPACES: Set<String> = setOf(Ns.PLATFORM, Ns.ORGANIZATION, Ns.PROJECT, Ns.SUBJECT, Ns.SOURCE, Ns.USER)

        /** Every (namespace, relation) the projector emits; `nobody` and the permit names are never written or touched. */
        val DEFAULT_OWNED: Set<Pair<String, String>> = setOf(
            Ns.PLATFORM to "sys_admins",
            Ns.ORGANIZATION to "admins", Ns.ORGANIZATION to "projects",
            Ns.PROJECT to "organization", Ns.PROJECT to "admins", Ns.PROJECT to "owners",
            Ns.PROJECT to "affiliates", Ns.PROJECT to "analysts",
            Ns.SUBJECT to "project", Ns.SUBJECT to "former_projects", Ns.SUBJECT to "self",
            Ns.SOURCE to "subject", Ns.SOURCE to "project",
            Ns.USER to "organizations", Ns.USER to "projects",
        )

        private val JVM_LOCKS = Array(64) { ReentrantLock() }

        /** `Namespace#relation` entries must be pairs MP writes; anything else would let MP delete another writer's tuples. */
        fun parseOwned(entries: Set<String>): Set<Pair<String, String>> {
            if (entries.isEmpty()) return DEFAULT_OWNED
            return entries.mapTo(HashSet()) {
                val pair = it.substringBefore('#') to it.substringAfter('#', "")
                require(pair in DEFAULT_OWNED) { "managementportal.authorization.keto.owned-relations: unknown pair '$it'" }
                pair
            }
        }

        private val log = LoggerFactory.getLogger(KetoRelay::class.java)
        private const val MAX_ERROR = 4000
        private const val MAX_BACKOFF_SECONDS = 300L
    }
}
