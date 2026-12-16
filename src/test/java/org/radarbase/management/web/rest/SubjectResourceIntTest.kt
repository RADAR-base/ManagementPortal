package org.radarbase.management.web.rest

import org.assertj.core.api.Assertions
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.MockitoAnnotations
import org.radarbase.auth.authentication.OAuthHelper
import org.radarbase.management.ManagementPortalTestApp
import org.radarbase.management.domain.Subject
import org.radarbase.management.repository.SubjectRepository
import org.radarbase.management.service.SourceService
import org.radarbase.management.service.SourceTypeService
import org.radarbase.management.service.SubjectService
import org.radarbase.management.service.SubjectServiceTest
import org.radarbase.management.service.dto.MinimalSourceDetailsDTO
import org.radarbase.management.service.dto.ProjectDTO
import org.radarbase.management.service.dto.SourceDTO
import org.radarbase.management.service.dto.SourceTypeDTO
import org.radarbase.management.service.dto.SubjectDTO
import org.radarbase.management.service.mapper.SubjectMapper
import org.radarbase.management.web.rest.errors.ExceptionTranslator
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.web.PageableHandlerMethodArgumentResolver
import org.springframework.http.MediaType
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.mock.web.MockFilterConfig
import org.springframework.test.context.junit.jupiter.SpringExtension
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.result.MockMvcResultMatchers
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder
import org.springframework.test.context.transaction.TestTransaction
import org.springframework.transaction.annotation.Transactional
import java.util.*
import java.util.stream.Collectors
import javax.servlet.ServletException
import kotlinx.coroutines.runBlocking

/**
 * Test class for the SubjectResource REST controller.
 *
 * @see SubjectResource
 */
@ExtendWith(SpringExtension::class)
@SpringBootTest(classes = [ManagementPortalTestApp::class])
internal class SubjectResourceIntTest(
    @Autowired private val subjectResource: SubjectResource,
    @Autowired private val subjectRepository: SubjectRepository,
    @Autowired private val subjectMapper: SubjectMapper,
    @Autowired private val subjectService: SubjectService,
    @Autowired private val sourceService: SourceService,
    @Autowired private val projectRepository: org.radarbase.management.repository.ProjectRepository,
    @Autowired private val projectService: org.radarbase.management.service.ProjectService,
    @Autowired private val sourceRepository: org.radarbase.management.repository.SourceRepository,
    @Autowired private val sourceTypeService: SourceTypeService,
    @Autowired private val jacksonMessageConverter: MappingJackson2HttpMessageConverter,
    @Autowired private val pageableArgumentResolver: PageableHandlerMethodArgumentResolver,
    @Autowired private val exceptionTranslator: ExceptionTranslator,
) {
    private lateinit var restSubjectMockMvc: MockMvc

    @BeforeEach
    @Throws(ServletException::class)
    fun setUp() {
        MockitoAnnotations.openMocks(this)

        val filter = OAuthHelper.createAuthenticationFilter()
        filter.init(MockFilterConfig())
        restSubjectMockMvc =
            MockMvcBuilders.standaloneSetup(subjectResource).setCustomArgumentResolvers(pageableArgumentResolver)
                .setControllerAdvice(exceptionTranslator).setMessageConverters(jacksonMessageConverter)
                .addFilter<StandaloneMockMvcBuilder>(filter) // add the oauth token by default to all requests for this mockMvc
                .defaultRequest<StandaloneMockMvcBuilder>(
                    MockMvcRequestBuilders.get("/").with(OAuthHelper.bearerToken())
                ).build()
    }

    /**
     * Several tests commit their data. End the test's own transaction (it commits if the test flagged it
     * for commit, otherwise it rolls back), then remove the fixture subjects in a new transaction that is
     * committed, so later tests start clean.
     */
    @org.junit.jupiter.api.AfterEach
    fun removeCommittedSubjects() {
        if (!TestTransaction.isActive()) return
        TestTransaction.end()
        TestTransaction.start()
        subjectRepository.findAll()
            .filter { it.externalId in setOf(SubjectServiceTest.DEFAULT_ENTERNAL_ID, SubjectServiceTest.UPDATED_ENTERNAL_ID) }
            .forEach {
                sourceRepository.deleteAll(it.sources.toList())
                it.sources.clear()
                subjectRepository.delete(it)
            }
        TestTransaction.flagForCommit()
    }

    /** Performs the request; suspend controller methods only produce a response after the async dispatch. */
    private fun perform(
        request: org.springframework.test.web.servlet.RequestBuilder,
        mockMvc: MockMvc = restSubjectMockMvc,
    ): org.springframework.test.web.servlet.ResultActions {
        val result = mockMvc.perform(request)
        val mvcResult = result.andReturn()
        return if (mvcResult.request.isAsyncStarted) {
            mockMvc.perform(MockMvcRequestBuilders.asyncDispatch(mvcResult))
        } else {
            result
        }
    }

    @Test
    @Transactional
    @Throws(Exception::class)
    fun createSubjectWithMismatchedProjectIdAndNameIsRefused() {
      runBlocking {
        val before = subjectRepository.findAll().size
        val subjectDto: SubjectDTO = SubjectServiceTest.createEntityDTO()
        subjectDto.project!!.projectName = "radar" // id 1
        subjectDto.project!!.id = 2L // another existing project
        perform(
            MockMvcRequestBuilders.post("/api/subjects").contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(subjectDto))
        ).andExpect(MockMvcResultMatchers.status().isBadRequest())
        Assertions.assertThat(subjectRepository.findAll()).hasSize(before)
      }
    }

    /** A MockMvc whose caller only has ROLE_PROJECT_ADMIN on the given projects. */
    private fun projectAdminMockMvc(vararg projects: org.radarbase.management.domain.Project): MockMvc {
        val user = org.radarbase.management.domain.User()
        user.id = 2L
        user.setLogin("admin")
        user.activated = true
        user.roles = projects.map {
            org.radarbase.management.domain.Role(org.radarbase.management.domain.Authority("ROLE_PROJECT_ADMIN"), it)
        }.toMutableSet()
        val filter = OAuthHelper.createAuthenticationFilter(user)
        filter.init(MockFilterConfig())
        return MockMvcBuilders.standaloneSetup(subjectResource).setCustomArgumentResolvers(pageableArgumentResolver)
            .setControllerAdvice(exceptionTranslator).setMessageConverters(jacksonMessageConverter)
            .addFilter<StandaloneMockMvcBuilder>(filter)
            .defaultRequest<StandaloneMockMvcBuilder>(
                MockMvcRequestBuilders.get("/").with(OAuthHelper.bearerToken())
            ).build()
    }

    private fun projectByName(name: String) = projectRepository.findOneWithEagerRelationshipsByName(name)!!

    private fun subjectDtoIn(projectName: String): SubjectDTO = runBlocking {
        val dto = SubjectServiceTest.createEntityDTO()
        val project = projectByName(projectName)
        dto.project!!.id = project.id
        dto.project!!.projectName = project.projectName
        subjectService.createSubject(dto)!!
    }

    private fun asUpdate(subject: SubjectDTO, target: org.radarbase.management.domain.Project): SubjectDTO {
        val dto = subjectMapper.subjectToSubjectDTO(subjectRepository.findById(subject.id!!).get())!!
        dto.project = ProjectDTO().also { it.id = target.id; it.projectName = target.projectName }
        return dto
    }

    private fun activeProjectName(subject: SubjectDTO) =
        subjectRepository.findById(subject.id!!).get().activeProject?.projectName

    @Test
    @Transactional
    @Throws(Exception::class)
    fun projectAdminOfAcannotPullSubjectOfBIntoA(): Unit = runBlocking {
        val a = projectByName("radar")
        val subjectOfB = subjectDtoIn("Radar-Pilot-01")
        perform(
            MockMvcRequestBuilders.put("/api/subjects").contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(asUpdate(subjectOfB, a))),
            projectAdminMockMvc(a),
        ).andExpect(MockMvcResultMatchers.status().isForbidden())
        Assertions.assertThat(activeProjectName(subjectOfB)).isEqualTo("Radar-Pilot-01")
    }

    @Test
    @Transactional
    @Throws(Exception::class)
    fun projectAdminOfAcannotDiscontinueSubjectOfB(): Unit = runBlocking {
        val a = projectByName("radar")
        val subjectOfB = subjectDtoIn("Radar-Pilot-01")
        perform(
            MockMvcRequestBuilders.put("/api/subjects/discontinue").contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(asUpdate(subjectOfB, a))),
            projectAdminMockMvc(a),
        ).andExpect(MockMvcResultMatchers.status().isForbidden())
        Assertions.assertThat(subjectRepository.findById(subjectOfB.id!!).get().removed).isFalse()
    }

    @Test
    @Transactional
    @Throws(Exception::class)
    fun adminOfAandCcanMoveSubjectFromAtoC(): Unit = runBlocking {
        val a = projectByName("radar")
        val cDto = ProjectDTO().also { it.projectName = "move-target-c"; it.description = "d"; it.location = "l" }
        projectService.save(cDto)
        val c = projectByName("move-target-c")
        val subjectOfA = subjectDtoIn("radar")
        perform(
            MockMvcRequestBuilders.put("/api/subjects").contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(asUpdate(subjectOfA, c))),
            projectAdminMockMvc(a, c),
        ).andExpect(MockMvcResultMatchers.status().isOk())
        Assertions.assertThat(activeProjectName(subjectOfA)).isEqualTo("move-target-c")
    }

    @Test
    @Transactional
    @Throws(Exception::class)
    fun adminOfAonlyCannotMoveSubjectFromAtoC(): Unit = runBlocking {
        val a = projectByName("radar")
        projectService.save(ProjectDTO().also { it.projectName = "move-target-d"; it.description = "d"; it.location = "l" })
        val d = projectByName("move-target-d")
        val subjectOfA = subjectDtoIn("radar")
        perform(
            MockMvcRequestBuilders.put("/api/subjects").contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(asUpdate(subjectOfA, d))),
            projectAdminMockMvc(a),
        ).andExpect(MockMvcResultMatchers.status().isForbidden())
        Assertions.assertThat(activeProjectName(subjectOfA)).isEqualTo("radar")
    }

    private fun moveAsSysAdmin(subject: SubjectDTO, target: org.radarbase.management.domain.Project) = runBlocking {
        subjectService.updateSubject(asUpdate(subject, target))
    }

    @Test
    @Transactional
    @Throws(Exception::class)
    fun adminOfAcannotActOnSubjectMovedFromAtoB(): Unit = runBlocking {
        val a = projectByName("radar")
        val b = projectByName("Radar-Pilot-01")
        val subject = subjectDtoIn("radar")
        moveAsSysAdmin(subject, b)
        assertThat(activeProjectName(subject)).isEqualTo("Radar-Pilot-01")
        val aAdmin = projectAdminMockMvc(a)
        // cannot move it back, discontinue or delete it
        perform(
            MockMvcRequestBuilders.put("/api/subjects").contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(asUpdate(subject, a))),
            aAdmin,
        ).andExpect(MockMvcResultMatchers.status().isForbidden())
        perform(
            MockMvcRequestBuilders.put("/api/subjects/discontinue").contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(asUpdate(subject, a))),
            aAdmin,
        ).andExpect(MockMvcResultMatchers.status().isForbidden())
        perform(MockMvcRequestBuilders.delete("/api/subjects/{login}", subject.login), aAdmin)
            .andExpect(MockMvcResultMatchers.status().isForbidden())
        assertThat(subjectRepository.findById(subject.id!!).get().removed).isFalse()
        assertThat(activeProjectName(subject)).isEqualTo("Radar-Pilot-01")
        // but still reads it, as a former project
        perform(MockMvcRequestBuilders.get("/api/subjects/{login}/revisions", subject.login), aAdmin)
            .andExpect(MockMvcResultMatchers.status().isOk())
    }

    @Test
    @Transactional
    @Throws(Exception::class)
    fun adminOfAcanActOnSubjectMovedFromBtoA(): Unit = runBlocking {
        val a = projectByName("radar")
        val b = projectByName("Radar-Pilot-01")
        val subject = subjectDtoIn("Radar-Pilot-01")
        moveAsSysAdmin(subject, a)
        val aAdmin = projectAdminMockMvc(a)
        perform(
            MockMvcRequestBuilders.put("/api/subjects").contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(asUpdate(subject, a))),
            aAdmin,
        ).andExpect(MockMvcResultMatchers.status().isOk())
        perform(
            MockMvcRequestBuilders.put("/api/subjects/discontinue").contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(asUpdate(subject, a))),
            aAdmin,
        ).andExpect(MockMvcResultMatchers.status().isOk())
        assertThat(b.projectName).isEqualTo("Radar-Pilot-01")
    }

    @Test
    @Transactional
    @Throws(Exception::class)
    fun adminOfAcannotTakeSourceOfSubjectInB(): Unit = runBlocking {
        val a = projectByName("radar")
        val createdSource = sourceService.save(createSource())
        val bDto = SubjectServiceTest.createEntityDTO()
        bDto.project!!.id = projectByName("Radar-Pilot-01").id
        bDto.project!!.projectName = "Radar-Pilot-01"
        bDto.sources = setOf(
            MinimalSourceDetailsDTO().id(createdSource.id).sourceName(createdSource.sourceName)
                .sourceTypeId(createdSource.sourceType?.id).sourceId(createdSource.sourceId!!)
        )
        val subjectOfB = subjectService.createSubject(bDto)!!
        val subjectOfA = subjectDtoIn("radar")
        val update = asUpdate(subjectOfA, a)
        update.sources = bDto.sources
        perform(
            MockMvcRequestBuilders.put("/api/subjects").contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(update)),
            projectAdminMockMvc(a),
        ).andExpect(MockMvcResultMatchers.status().isForbidden())
        assertThat(subjectRepository.findById(subjectOfB.id!!).get().sources.map { it.sourceId })
            .contains(createdSource.sourceId)
        assertThat(subjectRepository.findById(subjectOfA.id!!).get().sources).isEmpty()
    }

    @Test
    @Transactional
    fun denialsOnSubjectOfOtherProjectNameNeitherProjectNorLogin(): Unit = runBlocking {
        val a = projectByName("radar")
        val subjectOfB = subjectDtoIn("Radar-Pilot-01")
        val login = subjectOfB.login!!
        val mvc = projectAdminMockMvc(a)
        listOf(
            MockMvcRequestBuilders.get("/api/subjects/{login}", login),
            MockMvcRequestBuilders.get("/api/subjects/{login}/revisions", login),
            MockMvcRequestBuilders.delete("/api/subjects/{login}", login),
            MockMvcRequestBuilders.post("/api/subjects/{login}/sources/{n}", login, "any")
                .contentType(TestUtil.APPLICATION_JSON_UTF8).content("{}"),
        ).forEach { req ->
            val body = perform(req, mvc).andExpect(MockMvcResultMatchers.status().isForbidden())
                .andReturn().response.contentAsString
            assertThat(body).doesNotContain(login).doesNotContain("Radar-Pilot-01")
        }
    }

    @Test
    @Transactional
    fun subjectSourceAssignWithUuidNameIsRefused(): Unit = runBlocking {
        val subject = subjectDtoIn("radar")
        val dto = createSourceWithSourceTypeId().sourceName(java.util.UUID.randomUUID().toString())
        perform(
            MockMvcRequestBuilders.post("/api/subjects/{login}/sources", subject.login)
                .contentType(TestUtil.APPLICATION_JSON_UTF8).content(TestUtil.convertObjectToJsonBytes(dto))
        ).andExpect(MockMvcResultMatchers.status().isBadRequest())
    }

    @Test
    @Transactional
    @Throws(Exception::class)
    fun unknownProjectIs403ForProjectAdminAnd400ForSysAdmin(): Unit = runBlocking {
        val a = projectByName("radar")
        val dto = SubjectServiceTest.createEntityDTO()
        dto.project!!.id = null
        dto.project!!.projectName = "no-such-project"
        val body = TestUtil.convertObjectToJsonBytes(dto)
        val unknown = perform(
            MockMvcRequestBuilders.post("/api/subjects").contentType(TestUtil.APPLICATION_JSON_UTF8).content(body),
            projectAdminMockMvc(a),
        ).andExpect(MockMvcResultMatchers.status().isForbidden()).andReturn().response.contentAsString
        dto.project!!.projectName = "Radar-Pilot-01" // exists, but the caller has no access
        val inaccessible = perform(
            MockMvcRequestBuilders.post("/api/subjects").contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(dto)),
            projectAdminMockMvc(a),
        ).andExpect(MockMvcResultMatchers.status().isForbidden()).andReturn().response.contentAsString
        assertThat(unknown.replace(Regex("\"timestamp\":\"[^\"]*\""), "")).isEqualTo(inaccessible.replace(Regex("\"timestamp\":\"[^\"]*\""), ""))
        assertThat(unknown).doesNotContain("Radar-Pilot-01").doesNotContain("no-such-project")
        perform(
            MockMvcRequestBuilders.post("/api/subjects").contentType(TestUtil.APPLICATION_JSON_UTF8).content(body),
        ).andExpect(MockMvcResultMatchers.status().isBadRequest())
    }

    @Test
    @Transactional
    @Throws(Exception::class)
    fun createSubject(): Unit = runBlocking {
        val databaseSizeBeforeCreate = subjectRepository.findAll().size

        // Create the Subject
        val subjectDto: SubjectDTO = SubjectServiceTest.createEntityDTO()
        perform(
            MockMvcRequestBuilders.post("/api/subjects").contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(subjectDto))
        ).andExpect(MockMvcResultMatchers.status().isCreated())

        // Validate the Subject in the database
        val subjectList = subjectRepository.findAll()
        Assertions.assertThat(subjectList).hasSize(databaseSizeBeforeCreate + 1)
        val testSubject = subjectList[subjectList.size - 1]
        Assertions.assertThat(testSubject.externalLink).isEqualTo(SubjectServiceTest.DEFAULT_EXTERNAL_LINK)
        Assertions.assertThat(testSubject.externalId).isEqualTo(SubjectServiceTest.DEFAULT_ENTERNAL_ID)
        Assertions.assertThat(testSubject.removed).isEqualTo(SubjectServiceTest.DEFAULT_REMOVED)
        Assertions.assertThat(testSubject.user!!.roles.size).isEqualTo(1)
    }

    @Test
    @Transactional
    @Throws(Exception::class)
    fun createSubjectWithExistingId(): Unit = runBlocking {
        // Create a Subject
        val subjectDto = subjectService.createSubject(SubjectServiceTest.createEntityDTO())
        val databaseSizeBeforeCreate = subjectRepository.findAll().size

        // An entity with an existing ID cannot be created, so this API call must fail
        perform(
            MockMvcRequestBuilders.post("/api/subjects").contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(subjectDto))
        ).andExpect(MockMvcResultMatchers.status().isBadRequest())

        // Validate the Alice in the database
        val subjectList = subjectRepository.findAll()
        Assertions.assertThat(subjectList).hasSize(databaseSizeBeforeCreate)
    }

    @Throws(Exception::class)
    @Transactional
    @Test
    fun allSubjects(): Unit = runBlocking {
        // Initialize the database
        val subjectDto = subjectService.createSubject(SubjectServiceTest.createEntityDTO())

        // Get all the subjectList
        perform(MockMvcRequestBuilders.get("/api/subjects?sort=id,desc"))
            .andExpect(MockMvcResultMatchers.status().isOk())
            .andExpect(MockMvcResultMatchers.content().contentType(MediaType.APPLICATION_JSON)).andExpect(
                MockMvcResultMatchers.jsonPath("$.[*].id").value<Iterable<Int?>>(
                    Matchers.hasItem(
                        subjectDto!!.id!!.toInt()
                    )
                )
            ).andExpect(
                MockMvcResultMatchers.jsonPath("$.[*].externalLink")
                    .value<Iterable<String?>>(Matchers.hasItem(SubjectServiceTest.DEFAULT_EXTERNAL_LINK))
            ).andExpect(
                MockMvcResultMatchers.jsonPath("$.[*].externalId")
                    .value<Iterable<String?>>(Matchers.hasItem(SubjectServiceTest.DEFAULT_ENTERNAL_ID))
            ).andExpect(
                MockMvcResultMatchers.jsonPath("$.[*].status")
                    .value<Iterable<String?>>(Matchers.hasItem(SubjectServiceTest.DEFAULT_STATUS.toString()))
            )
    }

    @Throws(Exception::class)
    @Transactional
    @Test
    fun subject(): Unit = runBlocking {
        // Initialize the database
        val subjectDto = subjectService.createSubject(SubjectServiceTest.createEntityDTO())

        // Get the subject
        perform(MockMvcRequestBuilders.get("/api/subjects/{login}", subjectDto!!.login))
            .andExpect(MockMvcResultMatchers.status().isOk())
            .andExpect(MockMvcResultMatchers.content().contentType(MediaType.APPLICATION_JSON))
            .andExpect(MockMvcResultMatchers.jsonPath("$.id").value(subjectDto.id!!.toInt())).andExpect(
                MockMvcResultMatchers.jsonPath("$.externalLink").value(SubjectServiceTest.DEFAULT_EXTERNAL_LINK)
            ).andExpect(
                MockMvcResultMatchers.jsonPath("$.externalId").value(SubjectServiceTest.DEFAULT_ENTERNAL_ID)
            ).andExpect(
                MockMvcResultMatchers.jsonPath("$.status").value(SubjectServiceTest.DEFAULT_STATUS.toString())
            )
    }

    @Throws(Exception::class)
    @Transactional
    @Test
    fun nonExistingSubject() {
        // Get the subject
        perform(MockMvcRequestBuilders.get("/api/subjects/{id}", Long.MAX_VALUE))
            .andExpect(MockMvcResultMatchers.status().isNotFound())
    }

    @Test
    @Transactional
    @Throws(Exception::class)
    fun updateSubject(): Unit = runBlocking {
        // Initialize the database
        var subjectDto = subjectService.createSubject(SubjectServiceTest.createEntityDTO())
        val databaseSizeBeforeUpdate = subjectRepository.findAll().size

        // Update the subject
        val updatedSubject = subjectRepository.findById(subjectDto!!.id!!).get()
        updatedSubject.externalLink(SubjectServiceTest.UPDATED_EXTERNAL_LINK)
            .externalId(SubjectServiceTest.UPDATED_ENTERNAL_ID).removed = SubjectServiceTest.UPDATED_REMOVED
        subjectDto = subjectMapper.subjectToSubjectDTO(updatedSubject)
        perform(
            MockMvcRequestBuilders.put("/api/subjects").contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(subjectDto))
        ).andExpect(MockMvcResultMatchers.status().isOk())

        // Validate the Subject in the database
        val subjectList = subjectRepository.findAll()
        Assertions.assertThat(subjectList).hasSize(databaseSizeBeforeUpdate)
        val testSubject = subjectList[subjectList.size - 1]
        Assertions.assertThat(testSubject.externalLink).isEqualTo(SubjectServiceTest.UPDATED_EXTERNAL_LINK)
        Assertions.assertThat(testSubject.externalId).isEqualTo(SubjectServiceTest.UPDATED_ENTERNAL_ID)
        Assertions.assertThat(testSubject.removed).isEqualTo(SubjectServiceTest.UPDATED_REMOVED)
    }

    @Test
    @Transactional
    @Throws(Exception::class)
    fun updateSubjectWithNewProject(): Unit = runBlocking {
        // Initialize the database
        var subjectDto = subjectService.createSubject(SubjectServiceTest.createEntityDTO())
        val databaseSizeBeforeUpdate = subjectRepository.findAll().size

        // Update the subject
        val updatedSubject = subjectRepository.findById(subjectDto!!.id!!).get()
        updatedSubject.externalLink(SubjectServiceTest.UPDATED_EXTERNAL_LINK)
            .externalId(SubjectServiceTest.UPDATED_ENTERNAL_ID).removed = SubjectServiceTest.UPDATED_REMOVED
        subjectDto = subjectMapper.subjectToSubjectDTO(updatedSubject)
        val newProject = ProjectDTO()
        newProject.id = 2L
        newProject.projectName = "Radar-Pilot-01"
        newProject.location = "new location"
        subjectDto!!.project = newProject
        perform(
            MockMvcRequestBuilders.put("/api/subjects").contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(subjectDto))
        ).andExpect(MockMvcResultMatchers.status().isOk())

        // Validate the Subject in the database
        val subjectList = subjectRepository.findAll()
        Assertions.assertThat(subjectList).hasSize(databaseSizeBeforeUpdate)
        val testSubject = subjectList[subjectList.size - 1]
        Assertions.assertThat(testSubject.externalLink).isEqualTo(SubjectServiceTest.UPDATED_EXTERNAL_LINK)
        Assertions.assertThat(testSubject.externalId).isEqualTo(SubjectServiceTest.UPDATED_ENTERNAL_ID)
        Assertions.assertThat(testSubject.removed).isEqualTo(SubjectServiceTest.UPDATED_REMOVED)
        Assertions.assertThat(testSubject.user!!.roles.size).isEqualTo(2)
    }

    @Test
    @Transactional
    @Throws(Exception::class)
    fun updateNonExistingSubject(): Unit = runBlocking {
        val databaseSizeBeforeUpdate = subjectRepository.findAll().size

        // Create the Subject
        val subjectDto: SubjectDTO = SubjectServiceTest.createEntityDTO()

        // If the entity doesn't have an ID, it will be created instead of just being updated
        perform(
            MockMvcRequestBuilders.put("/api/subjects").contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(subjectDto))
        ).andExpect(MockMvcResultMatchers.status().isCreated())

        // Validate the Subject in the database
        val subjectList = subjectRepository.findAll()
        Assertions.assertThat(subjectList).hasSize(databaseSizeBeforeUpdate + 1)
    }

    @Test
    @Transactional
    @Throws(Exception::class)
    fun deleteSubject(): Unit = runBlocking {
        // Initialize the database
        val subjectDto = subjectService.createSubject(SubjectServiceTest.createEntityDTO())
        val databaseSizeBeforeDelete = subjectRepository.findAll().size

        // Get the subject
        perform(
            MockMvcRequestBuilders.delete("/api/subjects/{login}", subjectDto!!.login)
                .accept(TestUtil.APPLICATION_JSON_UTF8)
        ).andExpect(MockMvcResultMatchers.status().isOk())

        // Validate the database is empty
        val subjectList = subjectRepository.findAll()
        Assertions.assertThat(subjectList).hasSize(databaseSizeBeforeDelete - 1)
    }

    @Test
    @Transactional
    @Throws(Exception::class)
    fun equalsVerifier() {
        assertTrue(TestUtil.equalsVerifier(Subject::class.java))
    }

    @Test
    @Transactional
    @Throws(Exception::class)
    fun dynamicSourceRegistrationWithId(): Unit = runBlocking {
        val databaseSizeBeforeCreate = subjectRepository.findAll().size

        // Create the Subject
        val subjectDto: SubjectDTO = SubjectServiceTest.createEntityDTO()
        perform(
            MockMvcRequestBuilders.post("/api/subjects").contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(subjectDto))
        ).andExpect(MockMvcResultMatchers.status().isCreated())

        // Validate the Subject in the database
        val subjectList = subjectRepository.findAll()
        Assertions.assertThat(subjectList).hasSize(databaseSizeBeforeCreate + 1)
        val testSubject = subjectList[subjectList.size - 1]
        val subjectLogin = testSubject.user!!.login
        assertNotNull(subjectLogin)

        // Create a source description
        val sourceRegistrationDto = createSourceWithSourceTypeId()
        perform(
            MockMvcRequestBuilders.post("/api/subjects/{login}/sources", subjectLogin)
                .contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(sourceRegistrationDto))
        ).andExpect(MockMvcResultMatchers.status().isOk())
            .andExpect(MockMvcResultMatchers.jsonPath("$.sourceId").isNotEmpty())

        // A source can not be assigned twice to a subject, so this call must fail
        Assertions.assertThat(sourceRegistrationDto.sourceId).isNull()
        perform(
            MockMvcRequestBuilders.post("/api/subjects/{login}/sources", subjectLogin)
                .contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(sourceRegistrationDto))
        ).andExpect(MockMvcResultMatchers.status().is4xxClientError())
    }

    @Test
    @Transactional
    @Throws(Exception::class)
    fun dynamicSourceRegistrationWithoutId(): Unit = runBlocking {
        val databaseSizeBeforeCreate = subjectRepository.findAll().size

        // Create the Subject
        val subjectDto: SubjectDTO = SubjectServiceTest.createEntityDTO()
        perform(
            MockMvcRequestBuilders.post("/api/subjects").contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(subjectDto))
        ).andExpect(MockMvcResultMatchers.status().isCreated())

        // Validate the Subject in the database
        val subjectList = subjectRepository.findAll()
        Assertions.assertThat(subjectList).hasSize(databaseSizeBeforeCreate + 1)
        val testSubject = subjectList[subjectList.size - 1]
        val subjectLogin = testSubject.user!!.login
        assertNotNull(subjectLogin)

        // Create a source description
        val sourceRegistrationDto = createSourceWithoutSourceTypeId()
        perform(
            MockMvcRequestBuilders.post("/api/subjects/{login}/sources", subjectLogin)
                .contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(sourceRegistrationDto))
        ).andExpect(MockMvcResultMatchers.status().isOk())
            .andExpect(MockMvcResultMatchers.jsonPath("$.sourceId").isNotEmpty())

        // A source can not be assigned twice to a subject, so this call must fail
        Assertions.assertThat(sourceRegistrationDto.sourceId).isNull()
        perform(
            MockMvcRequestBuilders.post("/api/subjects/{login}/sources", subjectLogin)
                .contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(sourceRegistrationDto))
        ).andExpect(MockMvcResultMatchers.status().is4xxClientError())

        // Get all the subjectList
        perform(
                MockMvcRequestBuilders.get(
                    "/api/subjects/{login}/sources?sort=id,desc",
                    subjectDto.login
                )
            ).andExpect(MockMvcResultMatchers.status().isOk())
            .andExpect(MockMvcResultMatchers.content().contentType(MediaType.APPLICATION_JSON))
            .andExpect(MockMvcResultMatchers.jsonPath("$.[*].id").isNotEmpty())
    }

    @Test
    @Transactional
    @Throws(Exception::class)
    fun dynamicSourceRegistrationWithoutDynamicRegistrationFlag(): Unit = runBlocking {
        val databaseSizeBeforeCreate = subjectRepository.findAll().size

        // Create the Subject
        val subjectDto: SubjectDTO = SubjectServiceTest.createEntityDTO()
        perform(
            MockMvcRequestBuilders.post("/api/subjects").contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(subjectDto))
        ).andExpect(MockMvcResultMatchers.status().isCreated())

        // Validate the Subject in the database
        val subjectList = subjectRepository.findAll()
        Assertions.assertThat(subjectList).hasSize(databaseSizeBeforeCreate + 1)
        val testSubject = subjectList[subjectList.size - 1]
        val subjectLogin = testSubject.user!!.login
        assertNotNull(subjectLogin)

        // Create a source description
        val sourceRegistrationDto = createSourceWithoutSourceTypeIdAndWithoutDynamicRegistration()
        perform(
            MockMvcRequestBuilders.post("/api/subjects/{login}/sources", subjectLogin)
                .contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(sourceRegistrationDto))
        ).andExpect(MockMvcResultMatchers.status().is4xxClientError())
            .andExpect(MockMvcResultMatchers.jsonPath("$.message").isNotEmpty())
    }

    @Throws(Exception::class)
    @Transactional
    @Test
    fun subjectSources(): Unit = runBlocking {
        // Initialize the database
        val subjectDtoToCreate: SubjectDTO = SubjectServiceTest.createEntityDTO()
        val createdSource = sourceService.save(createSource())
        val sourceDto = MinimalSourceDetailsDTO().id(createdSource.id).sourceName(createdSource.sourceName)
            .sourceTypeId(createdSource.sourceType?.id).sourceId(createdSource.sourceId!!)
        subjectDtoToCreate.sources = setOf(sourceDto)
        assertNotNull(sourceDto.id)
        val createdSubject = subjectService.createSubject(subjectDtoToCreate)
        assertFalse(createdSubject!!.sources.isEmpty())

        // Get the subject
        perform(
            MockMvcRequestBuilders.get(
                "/api/subjects/{login}/sources", createdSubject.login
            )
        ).andExpect(MockMvcResultMatchers.status().isOk())
            .andExpect(MockMvcResultMatchers.content().contentType(MediaType.APPLICATION_JSON))
            .andExpect(MockMvcResultMatchers.jsonPath("$.[0].id").value(createdSource.id!!.toInt())).andExpect(
                MockMvcResultMatchers.jsonPath("$.[0].sourceId").value(createdSource.sourceId.toString())
            )
    }

    @Throws(Exception::class)
    @Transactional
    @Test
    fun subjectSourcesWithQueryParam(): Unit = runBlocking {
        // Initialize the database
        val subjectDtoToCreate: SubjectDTO = SubjectServiceTest.createEntityDTO()
        val createdSource = sourceService.save(createSource())
        val sourceDto = MinimalSourceDetailsDTO().id(createdSource.id).sourceName(createdSource.sourceName)
            .sourceTypeId(createdSource.sourceType?.id).sourceId(createdSource.sourceId!!)
        subjectDtoToCreate.sources = setOf(sourceDto)
        assertNotNull(sourceDto.id)
        val createdSubject = subjectService.createSubject(subjectDtoToCreate)
        TestUtil.commitTransactionAndStartNew()
        assertNotNull(createdSubject!!.login)
        // Get the subject
        perform(
            MockMvcRequestBuilders.get(
                "/api/subjects/{login}/sources?withInactiveSources=true", createdSubject.login
            )
        ).andExpect(MockMvcResultMatchers.status().isOk())
            .andExpect(MockMvcResultMatchers.content().contentType(MediaType.APPLICATION_JSON))
            .andExpect(MockMvcResultMatchers.jsonPath("$.[*].id").value(createdSource.id!!.toInt())).andExpect(
                MockMvcResultMatchers.jsonPath("$.[*].sourceId").value(createdSource.sourceId.toString())
            )
    }

    @Throws(Exception::class)
    @Transactional
    @Test
    fun inactiveSubjectSourcesWithQueryParam(): Unit = runBlocking {
        // Initialize the database
        val subjectDtoToCreate: SubjectDTO = SubjectServiceTest.createEntityDTO()
        val createdSource = sourceService.save(createSource())
        val sourceDto = MinimalSourceDetailsDTO().id(createdSource.id).sourceName(createdSource.sourceName)
            .sourceTypeId(createdSource.sourceType?.id).sourceId(createdSource.sourceId!!)
        subjectDtoToCreate.sources = setOf(sourceDto)
        assertNotNull(sourceDto.id)
        val createdSubject = subjectService.createSubject(subjectDtoToCreate)
        TestUtil.commitTransactionAndStartNew()
        createdSubject!!.sources = emptySet()
        val updatedSubject = subjectService.updateSubject(createdSubject)
        TestUtil.commitTransactionAndStartNew()
        assertNotNull(updatedSubject!!.login)
        // Get the subject
        perform(
            MockMvcRequestBuilders.get(
                "/api/subjects/{login}/sources?withInactiveSources=true", updatedSubject.login
            )
        ).andExpect(MockMvcResultMatchers.status().isOk())
            .andExpect(MockMvcResultMatchers.content().contentType(MediaType.APPLICATION_JSON))
            .andExpect(MockMvcResultMatchers.jsonPath("$.[*].id").value(createdSource.id!!.toInt())).andExpect(
                MockMvcResultMatchers.jsonPath("$.[*].sourceId").value(createdSource.sourceId.toString())
            )

        // Get the subject
        perform(
                MockMvcRequestBuilders.get(
                    "/api/subjects/{login}/sources?withInactiveSources=false", updatedSubject.login
                )
            ).andExpect(MockMvcResultMatchers.status().isNotFound()) // no active sources left: the API answers 404
        // the 404 marked the shared transaction rollback-only
        TestTransaction.flagForRollback()
    }

    private fun createSource(): SourceDTO {
        val sourceDto = SourceDTO()
        sourceDto.assigned = false
        sourceDto.sourceId = UUID.randomUUID()
        sourceDto.sourceType = sourceTypeService.findAll()[0]
        sourceDto.sourceName = "something" + UUID.randomUUID()
        return sourceDto
    }

    private fun createSourceWithSourceTypeId(): MinimalSourceDetailsDTO {
        val sourceTypes =
            sourceTypeService.findAll().stream().filter { obj: SourceTypeDTO -> obj.canRegisterDynamically }
                .collect(Collectors.toList())
        Assertions.assertThat(sourceTypes.size).isPositive()
        val sourceType = sourceTypes[0]
        return source.sourceTypeId(sourceType.id)
    }

    private fun createSourceWithoutSourceTypeId(): MinimalSourceDetailsDTO {
        val sourceTypes =
            sourceTypeService.findAll().stream().filter { obj: SourceTypeDTO -> obj.canRegisterDynamically }
                .collect(Collectors.toList())
        Assertions.assertThat(sourceTypes.size).isPositive()
        val sourceType = sourceTypes[0]
        return source.sourceTypeCatalogVersion(sourceType.catalogVersion).sourceTypeModel(sourceType.model)
            .sourceTypeProducer(sourceType.producer)
    }

    private fun createSourceWithoutSourceTypeIdAndWithoutDynamicRegistration(): MinimalSourceDetailsDTO {
        val sourceTypes =
            sourceTypeService.findAll().filter { it: SourceTypeDTO -> !it.canRegisterDynamically }
        Assertions.assertThat(sourceTypes.size).isPositive()
        val sourceType = sourceTypes[0]
        return source.sourceTypeCatalogVersion(sourceType.catalogVersion).sourceTypeModel(sourceType.model)
            .sourceTypeProducer(sourceType.producer)
    }

    private val source: MinimalSourceDetailsDTO
        get() {
            val sourceRegistrationDto =
                MinimalSourceDetailsDTO().sourceName(SubjectServiceTest.PRODUCER + "-" + SubjectServiceTest.MODEL)
                    .attributes(Collections.singletonMap("something", "value"))
            Assertions.assertThat(sourceRegistrationDto.sourceId).isNull()
            return sourceRegistrationDto
        }

    @Test
    @Transactional
    @Throws(Exception::class)
    fun testDynamicRegistrationAndUpdateSourceAttributes(): Unit = runBlocking {
        val databaseSizeBeforeCreate = subjectRepository.findAll().size

        // Create the Subject
        val subjectDto: SubjectDTO = SubjectServiceTest.createEntityDTO()
        perform(
            MockMvcRequestBuilders.post("/api/subjects").contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(subjectDto))
        ).andExpect(MockMvcResultMatchers.status().isCreated())

        // Validate the Subject in the database
        val subjectList = subjectRepository.findAll()
        Assertions.assertThat(subjectList).hasSize(databaseSizeBeforeCreate + 1)
        val testSubject = subjectList[subjectList.size - 1]
        val subjectLogin = testSubject.user!!.login
        assertNotNull(subjectLogin)

        // Create a source description
        val sourceRegistrationDto = createSourceWithoutSourceTypeId()
        val result = perform(
            MockMvcRequestBuilders.post(
                "/api/subjects/{login}/sources", subjectLogin
            ).contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(sourceRegistrationDto))
        ).andExpect(MockMvcResultMatchers.status().isOk()).andReturn()
        val value = TestUtil.convertJsonStringToObject(
            result.response.contentAsString, MinimalSourceDetailsDTO::class.java
        ) as MinimalSourceDetailsDTO
        assertNotNull(value.sourceName)
        val attributes: MutableMap<String, String> = HashMap()
        attributes["TEST_KEY"] = "Value"
        attributes["ANDROID_VERSION"] = "something"
        attributes["Other"] = "test"
        perform(
            MockMvcRequestBuilders.post(
                "/api/subjects/{login}/sources/{sourceName}", subjectLogin, value.sourceName
            ).contentType(TestUtil.APPLICATION_JSON_UTF8).content(TestUtil.convertObjectToJsonBytes(attributes))
        ).andExpect(MockMvcResultMatchers.status().isOk())
            .andExpect(MockMvcResultMatchers.jsonPath("$.attributes").isNotEmpty())
    }
}
