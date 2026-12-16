package org.radarbase.management.web.rest

import com.fasterxml.jackson.databind.ObjectMapper
import io.micrometer.core.annotation.Timed
import org.radarbase.auth.exception.IdpException
import org.radarbase.auth.kratos.KratosSessionDTO
import org.radarbase.auth.kratos.SessionService
import org.radarbase.management.config.ManagementPortalProperties
import org.radarbase.management.config.annotations.IdentityServerDisabled
import org.radarbase.management.repository.UserRepository
import org.radarbase.management.security.Constants
import org.radarbase.management.service.KratosAdminClient
import org.radarbase.management.service.ProjectService
import org.radarbase.management.service.ResourceUriService
import org.radarbase.management.service.SubjectService
import org.radarbase.management.service.UserService
import org.radarbase.management.service.dto.KratosSubjectWebhookDTO
import org.radarbase.management.service.dto.ProjectDTO
import org.radarbase.management.service.dto.acceptsEnrolment
import org.radarbase.management.web.rest.errors.EntityName
import org.radarbase.management.web.rest.errors.NotFoundException
import org.radarbase.management.web.rest.util.HeaderUtil
import org.slf4j.LoggerFactory
import java.io.IOException
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * Kratos webhooks (spec §8.3). The shared secret (R69, R85) is checked by
 * [org.radarbase.management.security.KratosWebhookKeyFilter] before any of these run.
 */
@IdentityServerDisabled
@RestController
@RequestMapping("/api/webhook/kratos")
internal class WebhookResource(
        private val subjectService: SubjectService,
        private val projectService: ProjectService,
        private val userService: UserService,
        private val userRepository: UserRepository,
        private val objectMapper: ObjectMapper,
        managementPortalProperties: ManagementPortalProperties,
) {
    internal var sessionService: SessionService =
            SessionService(managementPortalProperties.identityServer.publicUrl)

    internal var kratosAdmin = KratosAdminClient(managementPortalProperties.identityServer.adminUrl)

    /**
     * POST /subjects/validate : Kratos registration hook with `response.parse: true`, run before the
     * identity is stored. 200 `{}` lets Kratos continue; 400 in Kratos' message format aborts the sign-up.
     */
    @PostMapping("/subjects/validate")
    @Timed
    fun validateSubject(
            @RequestBody(required = false) body: String?,
    ): ResponseEntity<Any> {
        val identity = parse(body)?.identity ?: return kratosRefusal("no identity")
        enrolment(identity) ?: return kratosRefusal(null)
        return ResponseEntity.ok(emptyMap<String, Any>())
    }

    /**
     * POST /subjects : Kratos registration hook run after the identity is stored. Creates a new,
     * inactive subject linked to that identity. Applies the same checks as [validateSubject] and never
     * binds to an existing subject or user.
     */
    @PostMapping("/subjects")
    @Timed
    suspend fun createSubject(
            @RequestBody(required = false) body: String?,
    ): ResponseEntity<Any> {
        val identity = parse(body)?.identity ?: return kratosRefusal("no identity")
        val identityId = identity.id?.takeIf { it.isNotBlank() } ?: return kratosRefusal("no identity id")
        val login = identity.traits?.projects?.firstOrNull()?.userId.orEmpty()
        // Kratos retries a hook that failed or timed out: an identity already linked to this login is done
        userRepository.findOneByIdentity(identityId)?.let {
            return if (it.login == login.lowercase()) {
                ResponseEntity.status(HttpStatus.CREATED).build()
            } else {
                kratosRefusal("identity $identityId is already linked")
            }
        }
        // Kratos stored the identity before calling this hook; it never rolls back, so every refusal
        // and failure from here on deletes it again, or the user is locked out with no subject (R89, R92).
        try {
            if (!kratosAdmin.identityExists(identityId)) return kratosRefusal("identity $identityId unknown to Kratos")
        } catch (ex: IOException) {
            throw IllegalStateException("Could not check identity $identityId at Kratos", ex)
        }
        val (project, subjectLogin) = enrolment(identity) ?: return compensated(identityId, null)
        var created: String? = null
        try {
            val email = identity.traits?.email.orEmpty()
            val subjectDto = subjectService.createSubject(subjectLogin, project, identityId, mapOf(EMAIL_ATTRIBUTE_KEY to email))
                ?: throw IllegalStateException("Failed to create subject for identity $identityId")
            created = subjectDto.login
            // writes metadata_public (mp_login, roles) to the Kratos identity
            val user = userService.getUserWithAuthoritiesByLogin(login = subjectDto.login!!)
                ?: throw IllegalStateException("Created subject for identity $identityId has no user")
            userService.updateUser(user.login!!, user.firstName, user.lastName, user.email, user.langKey)
            logger.info("Kratos identity {} enrolled as a subject in project {}", identityId, project.projectName)
            return ResponseEntity.created(ResourceUriService.getUri(subjectDto))
                    .headers(HeaderUtil.createEntityCreationAlert(EntityName.SUBJECT, identityId))
                    .build()
        } catch (ex: Exception) {
            logger.error("Creating the subject for identity {} failed: {}", identityId, ex.message)
            return compensated(identityId, created)
        }
    }

    /**
     * Removes what this call made (the subject, if it created one) and the Kratos identity, then
     * refuses the sign-up. If either delete fails the failure is raised so that Kratos retries, and the
     * identity is kept while a subject may still be linked to it. If a concurrent call has meanwhile
     * linked the identity to a subject, that call won: nothing is deleted and the sign-up succeeds (N1).
     */
    private suspend fun compensated(identityId: String, subjectLogin: String?): ResponseEntity<Any> {
        userRepository.findOneByIdentity(identityId)?.let {
            if (subjectLogin == null || it.login != subjectLogin) return ResponseEntity.status(HttpStatus.CREATED).build()
        }
        try {
            subjectLogin?.let { subjectService.deleteSubject(it) }
        } catch (ex: Exception) {
            logger.error("Could not delete subject {} created for identity {}: {}", subjectLogin, identityId, ex.message)
            throw IllegalStateException("Could not delete subject $subjectLogin, keeping Kratos identity $identityId", ex)
        }
        try {
            kratosAdmin.deleteIdentity(identityId)
        } catch (ex: Exception) {
            logger.error("Orphan Kratos identity {} could not be deleted, delete it by hand: {}", identityId, ex.message)
            throw IllegalStateException("Could not delete Kratos identity $identityId", ex)
        }
        return kratosRefusal(null)
    }

    /** POST /subjects/activate : Kratos verification hook. */
    @PostMapping("/subjects/activate")
    @Timed
    suspend fun activateUser(
            @RequestBody(required = false) body: String?,
    ): ResponseEntity<Void> {
        val webhookDTO = parse(body) ?: return ResponseEntity.badRequest().build()
        val identityId = webhookDTO.identity?.id ?: return ResponseEntity.badRequest().build()
        val sessionToken = webhookDTO.cookies?.get("ory_kratos_session")
                ?: return ResponseEntity.badRequest().build()

        val kratosIdentity = try {
            sessionService.getSession(sessionToken).identity
        } catch (ex: IdpException) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build()
        }
        if (kratosIdentity.id != identityId) return ResponseEntity.status(HttpStatus.FORBIDDEN).build()

        return when (kratosIdentity.schema_id) {
            KRATOS_SUBJECT_SCHEMA -> activateSubjectIdentity(identityId)
            KRATOS_RESEARCHER_SCHEMA -> activateResearcherIdentity(kratosIdentity, identityId)
            else -> ResponseEntity.badRequest().build()
        }
    }

    /** Activates the subject linked to the identity at creation; traits are ignored (spec §8.3). */
    private fun activateSubjectIdentity(identityId: String): ResponseEntity<Void> {
        val subject = subjectService.findOneByIdentity(identityId)
                ?: return ResponseEntity.status(HttpStatus.NOT_FOUND).build()
        // a discontinued participant stays deactivated, however often they verify (R86)
        if (subject.removed) {
            logger.info("Identity {} belongs to a removed subject, not activated", identityId)
            return ResponseEntity.ok().build()
        }
        subjectService.activateSubject(subject.user!!.login!!)

        return ResponseEntity.ok()
                .headers(HeaderUtil.createEntityUpdateAlert(EntityName.SUBJECT, identityId))
                .build()
    }

    private suspend fun activateResearcherIdentity(
            kratosIdentity: KratosSessionDTO.Identity,
            identityId: String
    ): ResponseEntity<Void> {
        val mpLogin = kratosIdentity.metadata_public?.mp_login
                ?: return ResponseEntity.badRequest().build()

        val userDto = userService.getUserDtoWithAuthoritiesByLogin(mpLogin)
                ?: return ResponseEntity.status(HttpStatus.NOT_FOUND).build()

        if (!userDto.isActivated) {
            userDto.isActivated = true
            userService.updateUser(userDto)
        }

        return ResponseEntity.ok()
                .headers(HeaderUtil.createEntityUpdateAlert(EntityName.USER, identityId))
                .build()
    }

    /**
     * The project (loaded from the database by name, R45) and the new login when the identity may
     * enrol; null otherwise. The reason is logged with ids only (R40).
     */
    private fun enrolment(identity: KratosSessionDTO.Identity): Pair<ProjectDTO, String>? {
        fun refuse(reason: String): Nothing? {
            logger.info("Kratos enrolment refused for identity {}: {}", identity.id, reason)
            return null
        }
        if (identity.schema_id != KRATOS_SUBJECT_SCHEMA) return refuse("schema is not $KRATOS_SUBJECT_SCHEMA")
        val traitsProject = identity.traits?.projects?.firstOrNull() ?: return refuse("no project")
        val projectName = traitsProject.id?.takeIf { it.isNotBlank() } ?: return refuse("no project id")
        val login = traitsProject.userId?.takeIf { it.isNotBlank() } ?: return refuse("no userId")
        // the same constraints as User.login, so that the creation after Kratos stores the identity cannot fail on them
        if (login != login.trim()) return refuse("userId has surrounding whitespace")
        if (login.length > 50 || !LOGIN_PATTERN.matches(login)) return refuse("userId is not a valid login")
        val project = try {
            projectService.findOneByName(projectName)
        } catch (ex: NotFoundException) {
            return refuse("unknown project")
        }
        if (!project.acceptsEnrolment()) return refuse("project $projectName is not accepting enrolment")
        // logins are stored lowercase, so look up the login as it would be stored
        if (userRepository.findOneByLogin(login.lowercase()) != null) return refuse("login exists")
        return project to login
    }

    private fun parse(body: String?): KratosSubjectWebhookDTO? = try {
        body?.let { objectMapper.readValue(it, KratosSubjectWebhookDTO::class.java) }
    } catch (ex: Exception) {
        null
    }

    /** A refusal in Kratos' error format, so that Kratos aborts the flow and shows the message. */
    private fun kratosRefusal(reason: String?): ResponseEntity<Any> {
        if (reason != null) logger.info("Kratos webhook refused: {}", reason)
        return ResponseEntity.badRequest().body(mapOf("messages" to listOf(mapOf(
                "instance_ptr" to "#/traits/projects",
                "messages" to listOf(mapOf("id" to 4000001, "text" to REFUSAL_TEXT, "type" to "error")),
        ))))
    }

    companion object {
        /** One text for every refusal, so sign-up does not reveal which projects or logins exist (R58). */
        private const val REFUSAL_TEXT = "This study is not accepting new participants."
        private val logger = LoggerFactory.getLogger(WebhookResource::class.java)
        private const val KRATOS_SUBJECT_SCHEMA = "subject"
        private const val KRATOS_RESEARCHER_SCHEMA = "researcher"
        private const val EMAIL_ATTRIBUTE_KEY = "email"
        private val LOGIN_PATTERN = Regex(Constants.ENTITY_ID_REGEX)
    }
}
