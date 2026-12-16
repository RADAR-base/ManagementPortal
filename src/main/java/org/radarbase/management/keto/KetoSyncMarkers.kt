package org.radarbase.management.keto

import org.hibernate.Hibernate
import org.hibernate.collection.spi.PersistentCollection
import org.hibernate.engine.spi.SessionFactoryImplementor
import org.hibernate.event.service.spi.EventListenerRegistry
import org.hibernate.event.spi.AbstractCollectionEvent
import org.hibernate.event.spi.EventSource
import org.hibernate.event.spi.EventType
import org.hibernate.event.spi.PostDeleteEvent
import org.hibernate.event.spi.PostDeleteEventListener
import org.hibernate.event.spi.PostInsertEvent
import org.hibernate.event.spi.PostInsertEventListener
import org.hibernate.event.spi.PostUpdateEvent
import org.hibernate.event.spi.PostUpdateEventListener
import org.hibernate.event.spi.PreCollectionRecreateEvent
import org.hibernate.event.spi.PreCollectionRecreateEventListener
import org.hibernate.event.spi.PreCollectionRemoveEvent
import org.hibernate.event.spi.PreCollectionRemoveEventListener
import org.hibernate.event.spi.PreCollectionUpdateEvent
import org.hibernate.event.spi.PreCollectionUpdateEventListener
import org.hibernate.persister.entity.EntityPersister
import org.radarbase.auth.authorization.RoleAuthority
import org.hibernate.event.spi.PreUpdateEvent
import org.hibernate.event.spi.PreUpdateEventListener
import org.radarbase.management.config.ManagementPortalProperties
import org.radarbase.management.domain.Authority
import org.radarbase.management.domain.Organization
import org.radarbase.management.domain.Project
import org.radarbase.management.domain.Role
import org.radarbase.management.domain.Source
import org.radarbase.management.domain.Subject
import org.radarbase.management.domain.User
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.sql.Timestamp
import java.time.Instant
import javax.annotation.PostConstruct
import javax.persistence.EntityManagerFactory

/**
 * Writes a [KetoSyncQueue] marker in the same database transaction as every change to an
 * organization, project, user, subject, source or a user's role set.
 *
 * Why Hibernate flush events: every write in MP goes through the JPA session, whichever service or
 * resource makes it, so none can be missed; a service-level call would have to be remembered at each
 * of the many call sites. The marker is a plain JDBC insert on the session's own connection (no
 * entity persist while flushing), so it commits or rolls back with the change.
 * Role collections use the Pre* events because Hibernate resets the collection snapshot (the old
 * elements) before the Post* events run.
 */
@Component
class KetoSyncMarkers(
    private val entityManagerFactory: EntityManagerFactory,
    private val properties: ManagementPortalProperties,
) :
    PreUpdateEventListener,
    PostInsertEventListener,
    PostUpdateEventListener,
    PostDeleteEventListener,
    PreCollectionRecreateEventListener,
    PreCollectionUpdateEventListener,
    PreCollectionRemoveEventListener {

    @PostConstruct
    fun register() {
        val registry = entityManagerFactory.unwrap(SessionFactoryImplementor::class.java)
            .serviceRegistry.getService(EventListenerRegistry::class.java)
        registry.appendListeners(EventType.PRE_UPDATE, this)
        registry.appendListeners(EventType.POST_INSERT, this)
        registry.appendListeners(EventType.POST_UPDATE, this)
        registry.appendListeners(EventType.POST_DELETE, this)
        registry.appendListeners(EventType.PRE_COLLECTION_RECREATE, this)
        registry.appendListeners(EventType.PRE_COLLECTION_UPDATE, this)
        registry.appendListeners(EventType.PRE_COLLECTION_REMOVE, this)
    }

    override fun requiresPostCommitHanding(persister: EntityPersister) = false

    /**
     * A detached `session.update` has no old state, so a rename cannot be seen after the UPDATE ran:
     * read the persisted name (and organization) on the same connection before it does.
     */
    override fun onPreUpdate(event: PreUpdateEvent): Boolean {
        if (event.oldState != null) return false
        val session = event.session
        val id = event.id
        when (val entity = event.entity) {
            is Organization -> entity.name?.let {
                mark(session, KetoEntityType.ORGANIZATION, it, renamedFrom(it, persisted(session, "select name from radar_organization where id = ?", id)))
            }
            is Project -> entity.projectName?.let {
                mark(session, KetoEntityType.PROJECT, it, renamedFrom(it, persisted(session, "select project_name from project where id = ?", id)))
                val oldOrg = persisted(session, "select o.name from radar_organization o join project p on p.organization_id = o.id where p.id = ?", id)
                setOfNotNull(entity.organization?.name, oldOrg).forEach { org -> mark(session, KetoEntityType.ORGANIZATION, org) }
            }
        }
        return false
    }

    private fun persisted(session: EventSource, sql: String, id: Any?): String? =
        session.doReturningWork { c ->
            c.prepareStatement(sql).use { st ->
                st.setObject(1, id)
                st.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
        }

    override fun onPostInsert(event: PostInsertEvent) = entityChanged(event.session, event.entity, event.persister, null)

    override fun onPostUpdate(event: PostUpdateEvent) = entityChanged(event.session, event.entity, event.persister, event.oldState, update = true)

    override fun onPostDelete(event: PostDeleteEvent) = entityChanged(event.session, event.entity, event.persister, null)

    override fun onPreRecreateCollection(event: PreCollectionRecreateEvent) = rolesChanged(event)

    override fun onPreUpdateCollection(event: PreCollectionUpdateEvent) = rolesChanged(event)

    override fun onPreRemoveCollection(event: PreCollectionRemoveEvent) = rolesChanged(event)

    private fun entityChanged(session: EventSource, entity: Any, persister: EntityPersister, oldState: Array<Any?>?, update: Boolean = false) {
        fun old(property: String): Any? = oldState?.get(persister.propertyNames.indexOf(property))
        // an update without old state was already marked in onPreUpdate
        if (update && oldState == null && (entity is Organization || entity is Project)) return
        when (entity) {
            is Role -> roleChanged(session, entity, old("project") as Project?, old("organization") as Organization?, old("authority") as Authority?)
            is Organization -> entity.name?.let { mark(session, KetoEntityType.ORGANIZATION, it, renamedFrom(it, old("name") as String?)) }
            is Project -> {
                val name = entity.projectName ?: return
                mark(session, KetoEntityType.PROJECT, name, renamedFrom(name, old("projectName") as String?))
                // a project moved between organizations changes both organizations' project lists
                setOfNotNull(entity.organization?.name, (old("organization") as Organization?)?.name)
                    .forEach { mark(session, KetoEntityType.ORGANIZATION, it) }
            }
            is User -> entity.login?.let { mark(session, KetoEntityType.USER, it) }
            is Subject -> entity.user?.login?.let { mark(session, KetoEntityType.SUBJECT, it) }
            is Source -> {
                val id = entity.sourceId?.toString() ?: return
                // the name object must be cleared on rename and on (soft) delete, so keep the old name
                mark(session, KetoEntityType.SOURCE, id, (old("sourceName") as String?) ?: entity.sourceName)
            }
        }
    }

    /** A role row changed in place: everything that held it or now holds it changes its Keto tuples. */
    private fun roleChanged(session: EventSource, role: Role, oldProject: Project?, oldOrg: Organization?, oldAuthority: Authority?) {
        setOfNotNull(role.project?.projectName, oldProject?.projectName).forEach { mark(session, KetoEntityType.PROJECT, it) }
        setOfNotNull(role.organization?.name, oldOrg?.name).forEach { mark(session, KetoEntityType.ORGANIZATION, it) }
        if (role.authority?.name == RoleAuthority.SYS_ADMIN_AUTHORITY || oldAuthority?.name == RoleAuthority.SYS_ADMIN_AUTHORITY) {
            mark(session, KetoEntityType.PLATFORM, PLATFORM_KEY)
        }
        val holders = session.doReturningWork { c ->
            c.prepareStatement("select u.login from radar_user u join role_users ru on ru.users_id = u.id where ru.roles_id = ?").use { st ->
                st.setObject(1, role.id)
                st.executeQuery().use { rs -> generateSequence { if (rs.next()) rs.getString(1) else null }.toList() }
            }
        }
        holders.forEach {
            mark(session, KetoEntityType.USER, it)
            mark(session, KetoEntityType.SUBJECT, it)
        }
    }

    private fun rolesChanged(event: AbstractCollectionEvent) {
        val owner = event.affectedOwnerOrNull as? User ?: return
        val collection = event.collection
        // the role name is still null on recreate events, so filter on the element type instead
        if (collection.role?.endsWith(".roles") == false || !Hibernate.isInitialized(collection)) return
        val roles = HashSet<Role>()
        (collection as Iterable<*>).filterIsInstanceTo(roles)
        // for an update, the stored snapshot maps each old element to itself
        ((collection as PersistentCollection).storedSnapshot as? Map<*, *>)?.keys?.filterIsInstanceTo(roles)
        val session = event.session
        owner.login?.let {
            mark(session, KetoEntityType.USER, it)
            mark(session, KetoEntityType.SUBJECT, it)
        }
        for (role in roles) {
            role.project?.projectName?.let { mark(session, KetoEntityType.PROJECT, it) }
            role.organization?.name?.let { mark(session, KetoEntityType.ORGANIZATION, it) }
            if (role.authority?.name == RoleAuthority.SYS_ADMIN_AUTHORITY) mark(session, KetoEntityType.PLATFORM, PLATFORM_KEY)
        }
    }

    private fun renamedFrom(current: String, old: String?) = old?.takeIf { it != current }

    private fun mark(session: EventSource, type: KetoEntityType, key: String, previous: String? = null) {
        // R109: with Keto unconfigured nothing consumes markers; enabling it later relies on a resync
        if (properties.authorization.keto.writeUrl.isNullOrBlank()) return
        if (!firstInTransaction(type, key, previous)) return
        session.doWork { connection ->
            connection.prepareStatement(
                "insert into keto_sync_queue (entity_type, entity_key, previous_key, created_at, attempts) values (?, ?, ?, ?, 0)",
            ).use { st ->
                st.setString(1, type.name)
                st.setString(2, key)
                st.setString(3, previous)
                st.setTimestamp(4, Timestamp.from(Instant.now()))
                st.executeUpdate()
            }
        }
    }

    /** One marker per distinct change per transaction; outside a Spring transaction every call writes. */
    private fun firstInTransaction(type: KetoEntityType, key: String, previous: String?): Boolean {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) return true
        @Suppress("UNCHECKED_CAST")
        var seen = TransactionSynchronizationManager.getResource(RESOURCE) as MutableSet<List<Any?>>?
        if (seen == null) {
            seen = HashSet()
            TransactionSynchronizationManager.bindResource(RESOURCE, seen)
            TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
                override fun afterCompletion(status: Int) {
                    TransactionSynchronizationManager.unbindResourceIfPossible(RESOURCE)
                }
            })
        }
        return seen.add(listOf(type, key, previous))
    }

    companion object {
        const val PLATFORM_KEY = "radar"
        private val RESOURCE = KetoSyncMarkers::class.java.name
    }
}
