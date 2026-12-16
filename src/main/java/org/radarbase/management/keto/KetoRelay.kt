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
) {
    /** Earliest next attempt of failing markers, per marker id. Lost on restart, which only retries sooner. */
    private val retryAt = ConcurrentHashMap<Long, Instant>()

    /** Processes up to [limit] unprocessed markers in one transaction and returns how many succeeded. */
    suspend fun processBatch(limit: Int = 100): Int = withContext(Dispatchers.IO) {
        // the row locks must live as long as the transaction, so the Keto calls run inside it
        tx.execute { runBlocking { claimAndProcess(limit) } } ?: 0
    }

    private suspend fun claimAndProcess(limit: Int): Int {
        val now = Instant.now()
        retryAt.values.removeIf { it <= now }
        val skip = retryAt.keys.ifEmpty { setOf(-1L) }
        val batch = if (skipLocked) queue.claimSkippingLocked(limit, skip) else queue.claim(limit, skip)
        var done = 0
        for (marker in batch) {
            try {
                reconcile(derive(marker.entityType, marker.entityKey, marker.previousKey) + dependents(marker))
                marker.processedAt = Instant.now()
                marker.lastError = null
                retryAt.remove(marker.id)
                done++
            } catch (ex: Exception) {
                if (ex is kotlinx.coroutines.CancellationException) throw ex
                marker.attempts++
                marker.lastError = "${ex.javaClass.simpleName}: ${ex.message}".take(MAX_ERROR)
                retryAt[marker.id!!] = Instant.now().plusSeconds(min(1L shl min(marker.attempts, 30), MAX_BACKOFF_SECONDS))
                log.warn("keto_sync_failed marker={} type={} key={} attempts={} error={}", marker.id, marker.entityType, marker.entityKey, marker.attempts, ex.javaClass.simpleName)
            }
        }
        return done
    }

    /** Re-reconciles every entity in MP, fixing drift; returns the number of tuples written or deleted. */
    suspend fun resyncAll(): Int = withContext(Dispatchers.IO) {
        val all = buildList {
            add(PLATFORM to KetoSyncMarkers.PLATFORM_KEY)
            loader.organizationNames().forEach { add(ORGANIZATION to it) }
            loader.projectNames().forEach { add(PROJECT to it) }
            loader.userLogins().forEach { add(USER to it) }
            loader.subjectLogins().forEach { add(SUBJECT to it) }
            loader.sourceIds().forEach { add(SOURCE to it) }
        }
        var changed = 0
        for ((type, key) in all) {
            try {
                changed += tx.execute { runBlocking { reconcile(derive(type, key, null)) } } ?: 0
            } catch (ex: Exception) {
                if (ex is kotlinx.coroutines.CancellationException) throw ex
                log.warn("keto_resync_failed type={} key={} error={}", type, key, ex.javaClass.simpleName)
            }
        }
        loader.sourceIdsWithUuidShapedNames().forEach { log.warn("keto_source_name_uuid_shaped source={}", it) }
        log.info("keto_resync drifted={}", changed)
        changed
    }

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
    private fun dependents(marker: KetoSyncQueue): Map<KetoObject, Set<RelationTuple>> {
        val previous = marker.previousKey
        if (previous == null || previous == marker.entityKey) return emptyMap()
        val key = marker.entityKey
        val refs: List<Pair<KetoEntityType, String>> = when (marker.entityType) {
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

    private fun isOwned(t: RelationTuple) = (t.obj.namespace to t.relation) in owned

    companion object {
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

        private val log = LoggerFactory.getLogger(KetoRelay::class.java)
        private const val MAX_ERROR = 4000
        private const val MAX_BACKOFF_SECONDS = 300L
    }
}
