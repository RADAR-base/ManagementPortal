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
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.security.MessageDigest

/**
 * Kratos webhooks (spec §8.3). Every call must carry the shared secret in [WEBHOOK_KEY_HEADER] (R69).
 * Bodies are read as text and parsed only after the key check, so an unauthenticated caller always gets 401.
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

    private val webhookKeyDigest: ByteArray = managementPortalProperties.identityServer.webhookApiKey
            ?.takeIf { it.isNotBlank() }
            ?.let(::sha256)
            ?: throw IllegalStateException(
                    "managementportal.identityServer.webhookApiKey (MANAGEMENTPORTAL_IDENTITYSERVER_WEBHOOKAPIKEY) " +
                            "must be set when the Kratos webhooks are enabled " +
                            "(managementportal.identityServer.internal=false); Kratos must send it in the " +
                            "$WEBHOOK_KEY_HEADER header."
            )

    /**
     * POST /subjects/validate : Kratos registration hook with `response.parse: true`, run before the
     * identity is stored. 200 `{}` lets Kratos continue; 400 in Kratos' message format aborts the sign-up.
     */
    @PostMapping("/subjects/validate")
    @Timed
    fun validateSubject(
            @RequestHeader(WEBHOOK_KEY_HEADER, required = false) key: String?,
            @RequestBody(required = false) body: String?,
    ): ResponseEntity<Any> {
        if (!isAuthorized(key)) return unauthorized()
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
            @RequestHeader(WEBHOOK_KEY_HEADER, required = false) key: String?,
            @RequestBody(required = false) body: String?,
    ): ResponseEntity<Any> {
        if (!isAuthorized(key)) return unauthorized()
        val identity = parse(body)?.identity ?: return kratosRefusal("no identity")
        val identityId = identity.id?.takeIf { it.isNotBlank() } ?: return kratosRefusal("no identity id")
        val (project, login) = enrolment(identity) ?: return kratosRefusal(null)
        if (userRepository.findOneByIdentity(identityId) != null) {
            return kratosRefusal("identity $identityId is already linked")
        }
        val email = identity.traits?.email.orEmpty()
        val subjectDto = subjectService.createSubject(login, project, identityId, mapOf(EMAIL_ATTRIBUTE_KEY to email))
                ?: throw IllegalStateException("Failed to create subject for identity $identityId")

        // writes metadata_public (mp_login, roles) to the Kratos identity
        userService.getUserWithAuthoritiesByLogin(login = subjectDto.login!!)?.let { user ->
            try {
                userService.updateUser(user.login!!, user.firstName, user.lastName, user.email, user.langKey)
            } catch (ex: Exception) {
                logger.error("Failed to update associated identity for user {}: {}", user.login, ex.message)
            }
        }
        logger.info("Kratos identity {} enrolled as subject {} in project {}", identityId, subjectDto.login, project.projectName)

        return ResponseEntity.created(ResourceUriService.getUri(subjectDto))
                .headers(HeaderUtil.createEntityCreationAlert(EntityName.SUBJECT, identityId))
                .build()
    }

    /** POST /subjects/activate : Kratos verification hook. */
    @PostMapping("/subjects/activate")
    @Timed
    suspend fun activateUser(
            @RequestHeader(WEBHOOK_KEY_HEADER, required = false) key: String?,
            @RequestBody(required = false) body: String?,
    ): ResponseEntity<Void> {
        if (!isAuthorized(key)) return unauthorized()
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
        if (login.length > 50 || !LOGIN_PATTERN.matches(login)) return refuse("userId is not a valid login")
        val project = try {
            projectService.findOneByName(projectName)
        } catch (ex: NotFoundException) {
            return refuse("unknown project")
        }
        if (!project.acceptsEnrolment()) return refuse("project $projectName is not accepting enrolment")
        // logins are stored lowercase, so look up the login as it would be stored
        if (userRepository.findOneByLogin(login.lowercase()) != null) return refuse("login $login exists")
        return project to login
    }

    private fun parse(body: String?): KratosSubjectWebhookDTO? = try {
        body?.let { objectMapper.readValue(it, KratosSubjectWebhookDTO::class.java) }
    } catch (ex: Exception) {
        null
    }

    /** Timing-safe: both sides are hashed to the same length before the constant-time compare. */
    private fun isAuthorized(key: String?): Boolean =
            key != null && MessageDigest.isEqual(sha256(key), webhookKeyDigest)

    private fun <T> unauthorized(): ResponseEntity<T> = ResponseEntity.status(HttpStatus.UNAUTHORIZED).build()

    /** A refusal in Kratos' error format, so that Kratos aborts the flow and shows the message. */
    private fun kratosRefusal(reason: String?): ResponseEntity<Any> {
        if (reason != null) logger.info("Kratos webhook refused: {}", reason)
        return ResponseEntity.badRequest().body(mapOf("messages" to listOf(mapOf(
                "instance_ptr" to "#/traits/projects",
                "messages" to listOf(mapOf("id" to 4000001, "text" to REFUSAL_TEXT, "type" to "error")),
        ))))
    }

    companion object {
        const val WEBHOOK_KEY_HEADER = "X-Kratos-Webhook-Key"
        /** One text for every refusal, so sign-up does not reveal which projects or logins exist (R58). */
        private const val REFUSAL_TEXT = "This study is not accepting new participants."
        private val logger = LoggerFactory.getLogger(WebhookResource::class.java)
        private const val KRATOS_SUBJECT_SCHEMA = "subject"
        private const val KRATOS_RESEARCHER_SCHEMA = "researcher"
        private const val EMAIL_ATTRIBUTE_KEY = "email"
        private val LOGIN_PATTERN = Regex(Constants.ENTITY_ID_REGEX)

        private fun sha256(value: String): ByteArray =
                MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    }
}
