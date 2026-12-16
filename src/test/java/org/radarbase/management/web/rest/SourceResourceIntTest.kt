package org.radarbase.management.web.rest

import org.assertj.core.api.Assertions
import org.hamcrest.Matchers
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.mockito.MockitoAnnotations
import org.radarbase.auth.authentication.OAuthHelper
import org.radarbase.management.ManagementPortalTestApp
import org.radarbase.management.domain.Project
import org.radarbase.management.domain.Source
import org.radarbase.management.repository.ProjectRepository
import org.radarbase.management.repository.SourceRepository
import org.radarbase.management.service.AuthService
import org.radarbase.management.service.SourceService
import org.radarbase.management.service.SourceTypeService
import org.radarbase.management.service.mapper.SourceMapper
import org.radarbase.management.service.mapper.SourceTypeMapper
import org.radarbase.management.web.rest.errors.ExceptionTranslator
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.web.PageableHandlerMethodArgumentResolver
import org.springframework.http.MediaType
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.mock.web.MockFilterConfig
import org.springframework.test.context.junit.jupiter.SpringExtension
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.result.MockMvcResultHandlers
import org.springframework.test.web.servlet.result.MockMvcResultMatchers
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder
import org.springframework.transaction.annotation.Transactional
import java.util.*
import javax.servlet.ServletException

/**
 * Test class for the DeviceResource REST controller.
 *
 * @see SourceResource
 */
@ExtendWith(SpringExtension::class)
@SpringBootTest(classes = [ManagementPortalTestApp::class])
internal class SourceResourceIntTest(
    @Autowired private val sourceResource: SourceResource,

    @Autowired private val sourceRepository: SourceRepository,
    @Autowired private val sourceMapper: SourceMapper,
    @Autowired private val sourceTypeService: SourceTypeService,
    @Autowired private val sourceTypeMapper: SourceTypeMapper,
    @Autowired private val jacksonMessageConverter: MappingJackson2HttpMessageConverter,
    @Autowired private val pageableArgumentResolver: PageableHandlerMethodArgumentResolver,
    @Autowired private val exceptionTranslator: ExceptionTranslator,
    @Autowired private val projectRepository: ProjectRepository,
) {
    private lateinit var restDeviceMockMvc: MockMvc
    private lateinit var source: Source
    private lateinit var project: Project

    @BeforeEach
    @Throws(ServletException::class)
    fun setUp() {
        MockitoAnnotations.openMocks(this)
        val filter = OAuthHelper.createAuthenticationFilter()
        filter.init(MockFilterConfig())
        restDeviceMockMvc = MockMvcBuilders.standaloneSetup(sourceResource)
            .setCustomArgumentResolvers(pageableArgumentResolver)
            .setControllerAdvice(exceptionTranslator)
            .setMessageConverters(jacksonMessageConverter)
            .addFilter<StandaloneMockMvcBuilder>(filter)
            .defaultRequest<StandaloneMockMvcBuilder>(MockMvcRequestBuilders.get("/").with(OAuthHelper.bearerToken()))
            .alwaysDo<StandaloneMockMvcBuilder>(MockMvcResultHandlers.print()).build()
    }

    @BeforeEach
    fun initTest() {
        source = createEntity()
        val sourceTypeDtos = sourceTypeService.findAll()
        Assertions.assertThat(sourceTypeDtos.size).isPositive()
        source.sourceType = sourceTypeMapper.sourceTypeDTOToSourceType(sourceTypeDtos[0])
        project = projectRepository.findById(1L).get()
        source.project(project)
    }

    @Test
    @Transactional
    @Throws(Exception::class)
    fun createSource() {
        val databaseSizeBeforeCreate = sourceRepository.findAll().size

        // Create the Source
        val sourceDto = sourceMapper.sourceToSourceDTO(source)
        restDeviceMockMvc.perform(
            MockMvcRequestBuilders.post("/api/sources")
                .contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(sourceDto))
        )
            .andExpect(MockMvcResultMatchers.status().isCreated())

        // Validate the Source in the database
        val sourceList = sourceRepository.findAll()
        Assertions.assertThat(sourceList).hasSize(databaseSizeBeforeCreate + 1)
        val testSource = sourceList[sourceList.size - 1]
        Assertions.assertThat(testSource.assigned).isEqualTo(DEFAULT_ASSIGNED)
        Assertions.assertThat(testSource.sourceName).isEqualTo(DEFAULT_SOURCE_NAME)
        Assertions.assertThat(testSource.project!!.projectName).isEqualTo(project.projectName)
    }

    @Test
    @Transactional
    @Throws(Exception::class)
    fun createSourceWithExistingId() {
        val databaseSizeBeforeCreate = sourceRepository.findAll().size

        // Create the Source with an existing ID
        source.id = 1L
        val sourceDto = sourceMapper.sourceToSourceDTO(source)

        // An entity with an existing ID cannot be created, so this API call must fail
        restDeviceMockMvc.perform(
            MockMvcRequestBuilders.post("/api/sources")
                .contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(sourceDto))
        )
            .andExpect(MockMvcResultMatchers.status().isBadRequest())

        // Validate the Alice in the database
        val sourceList = sourceRepository.findAll()
        Assertions.assertThat(sourceList).hasSize(databaseSizeBeforeCreate)
    }

    @Test
    @Transactional
    @Throws(Exception::class)
    fun checkSourcePhysicalIdIsGenerated() {
        val databaseSizeBeforeTest = sourceRepository.findAll().size
        // set the field null
        source.sourceId = null

        // Create the Source
        val sourceDto = sourceMapper.sourceToSourceDTO(source)
        restDeviceMockMvc.perform(
            MockMvcRequestBuilders.post("/api/sources")
                .contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(sourceDto))
        )
            .andExpect(MockMvcResultMatchers.status().isCreated())
        val sourceList = sourceRepository.findAll()
        Assertions.assertThat(sourceList).hasSize(databaseSizeBeforeTest + 1)

        // find our created source
        val createdSource = sourceList.stream()
            .filter { s: Source? -> s!!.sourceName == DEFAULT_SOURCE_NAME }
            .findFirst()
            .orElse(null)
        Assertions.assertThat(createdSource).isNotNull()

        // check source id
        Assertions.assertThat(createdSource!!.sourceId).isNotNull()
    }

    @Test
    @Transactional
    @Throws(Exception::class)
    fun checkAssignedIsRequired() {
        val databaseSizeBeforeTest = sourceRepository.findAll().size
        // set the field null
        source.assigned = null

        // Create the Source, which fails.
        val sourceDto = sourceMapper.sourceToSourceDTO(source)
        restDeviceMockMvc.perform(
            MockMvcRequestBuilders.post("/api/sources")
                .contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(sourceDto))
        )
            .andExpect(MockMvcResultMatchers.status().isBadRequest())
        val sourceList = sourceRepository.findAll()
        Assertions.assertThat(sourceList).hasSize(databaseSizeBeforeTest)
    }

    @Throws(Exception::class)
    @Transactional
    @Test
    fun allSources() {
            // Initialize the database
            sourceRepository.saveAndFlush(source)

            // Get all the deviceList
            restDeviceMockMvc.perform(MockMvcRequestBuilders.get("/api/sources?sort=id,desc"))
                .andExpect(MockMvcResultMatchers.status().isOk())
                .andExpect(MockMvcResultMatchers.content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(
                    MockMvcResultMatchers.jsonPath("$.[*].id").value<Iterable<Int?>>(
                        Matchers.hasItem(
                            source.id!!.toInt()
                        )
                    )
                )
                .andExpect(
                    MockMvcResultMatchers.jsonPath("$.[*].sourceId").value(Matchers.everyItem(Matchers.notNullValue()))
                )
                .andExpect(
                    MockMvcResultMatchers.jsonPath("$.[*].assigned").value<Iterable<Boolean?>>(
                        Matchers.hasItem(DEFAULT_ASSIGNED)
                    )
                )
        }

    @Test
    @Transactional
    @Throws(Exception::class)
    fun getSource() {
        // Initialize the database
        sourceRepository.saveAndFlush(source)

        // Get the source
        restDeviceMockMvc.perform(MockMvcRequestBuilders.get("/api/sources/{sourceName}", source.sourceName))
            .andExpect(MockMvcResultMatchers.status().isOk())
            .andExpect(MockMvcResultMatchers.content().contentType(MediaType.APPLICATION_JSON))
            .andExpect(MockMvcResultMatchers.jsonPath("$.id").value(source.id!!.toInt()))
            .andExpect(MockMvcResultMatchers.jsonPath("$.sourceId").value(Matchers.notNullValue()))
            .andExpect(MockMvcResultMatchers.jsonPath("$.assigned").value(DEFAULT_ASSIGNED))
    }

    @Throws(Exception::class)
    @Transactional
    @Test
    fun nonExistingSource() {
            // Get the source
            restDeviceMockMvc.perform(MockMvcRequestBuilders.get("/api/sources/{id}", Long.MAX_VALUE))
                .andExpect(MockMvcResultMatchers.status().isNotFound())
        }

    @Test
    @Transactional
    @Throws(Exception::class)
    fun updateSource() {
        // Initialize the database
        sourceRepository.saveAndFlush(source)
        val databaseSizeBeforeUpdate = sourceRepository.findAll().size

        // Update the source
        val updatedSource = sourceRepository.findById(source.id!!).get()
        updatedSource
            .sourceId(UPDATED_SOURCE_PHYSICAL_ID)
            .assigned = UPDATED_ASSIGNED
        val sourceDto = sourceMapper.sourceToSourceDTO(updatedSource)
        restDeviceMockMvc.perform(
            MockMvcRequestBuilders.put("/api/sources")
                .contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(sourceDto))
        )
            .andExpect(MockMvcResultMatchers.status().isOk())

        // Validate the Source in the database
        val sourceList = sourceRepository.findAll()
        Assertions.assertThat(sourceList).hasSize(databaseSizeBeforeUpdate)
        val testSource = sourceList[sourceList.size - 1]
        Assertions.assertThat(testSource.sourceId).isEqualTo(UPDATED_SOURCE_PHYSICAL_ID)
        Assertions.assertThat(testSource.assigned).isEqualTo(UPDATED_ASSIGNED)
    }

    private fun projectAdminOfRadar(): MockMvc {
        val user = org.radarbase.management.domain.User()
        user.id = 2L
        user.setLogin("admin")
        user.activated = true
        user.roles = mutableSetOf(
            org.radarbase.management.domain.Role(org.radarbase.management.domain.Authority("ROLE_PROJECT_ADMIN"), project)
        )
        val filter = OAuthHelper.createAuthenticationFilter(user)
        filter.init(MockFilterConfig())
        return MockMvcBuilders.standaloneSetup(sourceResource).setControllerAdvice(exceptionTranslator)
            .setMessageConverters(jacksonMessageConverter).addFilter<StandaloneMockMvcBuilder>(filter)
            .defaultRequest<StandaloneMockMvcBuilder>(MockMvcRequestBuilders.get("/").with(OAuthHelper.bearerToken()))
            .build()
    }

    private fun projectRef(id: Long, name: String) =
        org.radarbase.management.service.dto.MinimalProjectDetailsDTO().also { it.id = id; it.projectName = name }

    @Test
    @Transactional
    fun projectAdminCannotCreateSourceInOtherProjectWithSpoofedName(): Unit {
        val other = projectRepository.findAll().first { it.id != project.id }
        val mvc = projectAdminOfRadar()
        fun post(ref: org.radarbase.management.service.dto.MinimalProjectDetailsDTO) =
            sourceMapper.sourceToSourceDTO(source).also { it.project = ref }.let {
                mvc.perform(
                    MockMvcRequestBuilders.post("/api/sources").contentType(TestUtil.APPLICATION_JSON_UTF8)
                        .content(TestUtil.convertObjectToJsonBytes(it))
                )
            }
        post(projectRef(other.id!!, project.projectName!!)).andExpect(MockMvcResultMatchers.status().isBadRequest())
        post(projectRef(other.id!!, other.projectName!!)).andExpect(MockMvcResultMatchers.status().isForbidden())
        post(projectRef(project.id!!, project.projectName!!)).andExpect(MockMvcResultMatchers.status().isCreated())
    }

    @Test
    @Transactional
    fun projectAdminCannotMoveSourceIntoOtherProject(): Unit {
        val other = projectRepository.findAll().first { it.id != project.id }
        sourceRepository.saveAndFlush(source)
        val mvc = projectAdminOfRadar()
        val cases = listOf(
            projectRef(other.id!!, project.projectName!!) to MockMvcResultMatchers.status().isBadRequest(),
            projectRef(other.id!!, other.projectName!!) to MockMvcResultMatchers.status().isForbidden(),
        )
        for ((ref, expected) in cases) {
            val dto = sourceMapper.sourceToSourceDTO(sourceRepository.findById(source.id!!).get()).also { it.project = ref }
            mvc.perform(
                MockMvcRequestBuilders.put("/api/sources").contentType(TestUtil.APPLICATION_JSON_UTF8)
                    .content(TestUtil.convertObjectToJsonBytes(dto))
            ).andExpect(expected)
        }
        sourceRepository.flush()
        Assertions.assertThat(sourceRepository.findById(source.id!!).get().project!!.id).isEqualTo(project.id)
    }

    @Test
    @Transactional
    fun createSourceWithUuidName_isRejected(): Unit {
        val dto = sourceMapper.sourceToSourceDTO(source)
        dto.sourceName = java.util.UUID.randomUUID().toString()
        restDeviceMockMvc.perform(
            MockMvcRequestBuilders.post("/api/sources")
                .contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(dto))
        ).andExpect(MockMvcResultMatchers.status().isBadRequest())
    }

    @Test
    @Transactional
    fun updateSourceName_uuidOnlyIfOwnSourceId(): Unit {
        sourceRepository.saveAndFlush(source)
        val own = sourceMapper.sourceToSourceDTO(sourceRepository.findById(source.id!!).get())
        fun put(name: String) = restDeviceMockMvc.perform(
            MockMvcRequestBuilders.put("/api/sources")
                .contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(own.also { it.sourceName = name }))
        )
        put(java.util.UUID.randomUUID().toString()).andExpect(MockMvcResultMatchers.status().isBadRequest())
        put(own.sourceId.toString().uppercase()).andExpect(MockMvcResultMatchers.status().isOk())
    }

    @Test
    @Transactional
    fun requireNameNotUuid_rules(): Unit {
        val id = java.util.UUID.randomUUID()
        org.radarbase.management.service.SourceService.requireNameNotUuid(null, null)
        org.radarbase.management.service.SourceService.requireNameNotUuid("watch-1", id)
        org.radarbase.management.service.SourceService.requireNameNotUuid(id.toString(), id)
        org.radarbase.management.service.SourceService.requireNameNotUuid(id.toString().uppercase(), id)
        listOf(id.toString() to null, java.util.UUID.randomUUID().toString() to id, "1-1-1-1-1" to id).forEach { (n, own) ->
            Assertions.assertThatThrownBy { org.radarbase.management.service.SourceService.requireNameNotUuid(n, own) }
                .isInstanceOf(org.radarbase.management.web.rest.errors.BadRequestException::class.java)
        }
    }

    @Test
    @Transactional
    @Throws(Exception::class)
    fun updateNonExistingSource() {
        val databaseSizeBeforeUpdate = sourceRepository.findAll().size

        // Create the Source
        val sourceDto = sourceMapper.sourceToSourceDTO(source)

        // If the entity doesn't have an ID, it will be created instead of just being updated
        restDeviceMockMvc.perform(
            MockMvcRequestBuilders.put("/api/sources")
                .contentType(TestUtil.APPLICATION_JSON_UTF8)
                .content(TestUtil.convertObjectToJsonBytes(sourceDto))
        )
            .andExpect(MockMvcResultMatchers.status().isCreated())

        // Validate the Source in the database
        val sourceList = sourceRepository.findAll()
        Assertions.assertThat(sourceList).hasSize(databaseSizeBeforeUpdate + 1)
    }

    @Test
    @Transactional
    @Throws(Exception::class)
    fun deleteSource() {
        // Initialize the database
        sourceRepository.saveAndFlush(source)
        val databaseSizeBeforeDelete = sourceRepository.findAll().size

        // Get the source
        restDeviceMockMvc.perform(
            MockMvcRequestBuilders.delete("/api/sources/{sourceName}", source.sourceName)
                .accept(TestUtil.APPLICATION_JSON_UTF8)
        )
            .andExpect(MockMvcResultMatchers.status().isOk())

        // Validate the database is empty
        val sourceList = sourceRepository.findAll()
        Assertions.assertThat(sourceList).hasSize(databaseSizeBeforeDelete - 1)
    }

    @Test
    @Transactional
    @Throws(Exception::class)
    fun equalsVerifier() {
        org.junit.jupiter.api.Assertions.assertTrue(TestUtil.equalsVerifier(Source::class.java))
    }

    companion object {
        private val DEFAULT_SOURCE_PHYSICAL_ID = UUID.randomUUID()
        private val UPDATED_SOURCE_PHYSICAL_ID = DEFAULT_SOURCE_PHYSICAL_ID
        private const val DEFAULT_SOURCE_NAME = "CCCCCCCCCC"
        private const val DEFAULT_ASSIGNED = false
        private const val UPDATED_ASSIGNED = true

        /**
         * Create an entity for this test.
         *
         *
         * This is a static method, as tests for other entities might also need it,
         * if they test an entity which requires the current entity.
         */
        fun createEntity(): Source {
            val s = Source()
                .sourceName(DEFAULT_SOURCE_NAME)

            s.assigned = DEFAULT_ASSIGNED
            return s
        }
    }
}
