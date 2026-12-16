package org.radarbase.management.keto

import kotlinx.coroutines.runBlocking
import org.radarbase.auth.authorization.RoleAuthority
import org.radarbase.auth.keto.KetoReadClient
import org.radarbase.auth.keto.KetoWriteClient
import org.radarbase.management.config.ManagementPortalProperties
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.security.access.annotation.Secured
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import javax.persistence.EntityManager
import javax.sql.DataSource

/** Wires the Keto relay, only when `managementportal.authorization.keto.write-url` is set. */
@Configuration
@ConditionalOnProperty("managementportal.authorization.keto.write-url")
class KetoRelayConfiguration {
    @Bean
    fun ketoRelay(
        properties: ManagementPortalProperties,
        queue: KetoSyncQueueRepository,
        loader: KetoFactsLoader,
        transactionManager: PlatformTransactionManager,
        dataSource: DataSource,
        em: EntityManager,
    ): KetoRelay {
        val keto = properties.authorization.keto
        val owned = KetoRelay.parseOwned(keto.ownedRelations)
        val postgres = dataSource.connection.use { it.metaData.databaseProductName.equals("PostgreSQL", ignoreCase = true) }
        return KetoRelay(
            queue, loader,
            KetoReadClient(requireNotNull(keto.readUrl) { "managementportal.authorization.keto.read-url is required with write-url" }),
            KetoWriteClient(requireNotNull(keto.writeUrl)),
            TransactionTemplate(transactionManager), owned, skipLocked = postgres,
            advisoryLock = if (postgres) { k -> em.createNativeQuery("select cast(pg_advisory_xact_lock(:k) as text)").setParameter("k", k).singleResult } else null,
        )
    }
}

@Component
@ConditionalOnProperty("managementportal.authorization.keto.write-url")
class KetoRelayScheduler(private val relay: KetoRelay, private val loader: KetoFactsLoader) {
    @EventListener(ApplicationReadyEvent::class)
    fun warnUuidShapedSourceNames() {
        loader.sourceIdsWithUuidShapedNames().forEach { log.warn("keto_source_name_uuid_shaped source={}", it) }
    }

    @Scheduled(fixedDelay = 5_000)
    fun relay() {
        try {
            runBlocking { relay.processBatch() }
        } catch (ex: Exception) {
            log.warn("keto_relay_failed error={}", ex.javaClass.simpleName)
        }
    }

    @Scheduled(cron = "0 0 3 * * ?")
    fun nightlyResync() {
        try {
            runBlocking { relay.resyncAll() }
            relay.purgeProcessed()
        } catch (ex: Exception) {
            log.warn("keto_resync_failed error={}", ex.javaClass.simpleName)
        }
    }

    private companion object {
        val log = LoggerFactory.getLogger(KetoRelayScheduler::class.java)
    }
}

@RestController
@RequestMapping("/api/admin/keto")
class KetoResyncResource(private val relay: ObjectProvider<KetoRelay>) {
    /** Re-derives every Keto tuple MP owns from its database and fixes drift. SYS_ADMIN only. */
    @PostMapping("/resync")
    @Secured(RoleAuthority.SYS_ADMIN_AUTHORITY)
    fun resync(): ResponseEntity<Map<String, Int>> {
        val r = relay.ifAvailable ?: return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build()
        val result = runBlocking { r.resync() }
        return ResponseEntity.ok(mapOf("changed" to result.changed, "failed" to result.failed))
    }
}
