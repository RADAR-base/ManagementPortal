package org.radarbase.management.keto

import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.time.Instant
import javax.persistence.Column
import javax.persistence.Entity
import javax.persistence.EnumType
import javax.persistence.Enumerated
import javax.persistence.GeneratedValue
import javax.persistence.GenerationType
import javax.persistence.Id
import javax.persistence.Table

enum class KetoEntityType { ORGANIZATION, PROJECT, SUBJECT, SOURCE, USER, PLATFORM }

/**
 * Marker row: "this entity changed, resync its Keto tuples". [entityKey] is the organization name,
 * project name, subject or user login, source id (UUID) or `radar`. [previousKey] is the old name
 * of a renamed organization/project, or for a source the (old or deleted) source name.
 */
@Entity
@Table(name = "keto_sync_queue")
class KetoSyncQueue(
    @Enumerated(EnumType.STRING)
    @Column(name = "entity_type", nullable = false, length = 16)
    var entityType: KetoEntityType = KetoEntityType.PLATFORM,
    @Column(name = "entity_key", nullable = false)
    var entityKey: String = "",
    @Column(name = "previous_key")
    var previousKey: String? = null,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null

    @Column(name = "created_at", nullable = false)
    var createdAt: Instant = Instant.now()

    @Column(nullable = false)
    var attempts: Int = 0

    @Column(name = "last_error", length = 4000)
    var lastError: String? = null

    @Column(name = "processed_at")
    var processedAt: Instant? = null
}

interface KetoSyncQueueRepository : JpaRepository<KetoSyncQueue, Long> {
    /** Postgres: rows another relay instance has locked are skipped, so instances never double-process. */
    @Query(
        nativeQuery = true,
        value = "select * from keto_sync_queue where processed_at is null and id not in (:skip) " +
            "order by id limit :limit for update skip locked",
    )
    fun claimSkippingLocked(@Param("limit") limit: Int, @Param("skip") skip: Collection<Long>): List<KetoSyncQueue>

    @Modifying
    @Query("delete from KetoSyncQueue q where q.processedAt is not null and q.processedAt < :before")
    fun deleteProcessedBefore(@Param("before") before: Instant): Int

    /** For databases without SKIP LOCKED (HSQLDB in tests): same rows, no locking. */
    @Query(
        nativeQuery = true,
        value = "select * from keto_sync_queue where processed_at is null and id not in (:skip) order by id limit :limit",
    )
    fun claim(@Param("limit") limit: Int, @Param("skip") skip: Collection<Long>): List<KetoSyncQueue>

    fun findAllByEntityTypeAndEntityKey(entityType: KetoEntityType, entityKey: String): List<KetoSyncQueue>
}
