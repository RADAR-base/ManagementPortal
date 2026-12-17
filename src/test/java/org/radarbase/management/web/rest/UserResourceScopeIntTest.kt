package org.radarbase.management.web.rest

import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.radarbase.auth.authentication.OAuthHelper
import org.radarbase.auth.authorization.RoleAuthority
import org.radarbase.management.ManagementPortalTestApp
import org.radarbase.management.domain.Authority
import org.radarbase.management.domain.Organization
import org.radarbase.management.domain.Project
import org.radarbase.management.domain.Role
import org.radarbase.management.domain.User
import org.radarbase.management.repository.ProjectRepository
import org.radarbase.management.repository.UserRepository
import org.radarbase.management.service.PasswordService
import org.radarbase.management.service.RoleService
import org.radarbase.management.service.dto.RoleDTO
import org.radarbase.management.web.rest.errors.ExceptionTranslator
import org.radarbase.management.web.rest.vm.ManagedUserVM
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.web.PageableHandlerMethodArgumentResolver
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.mock.web.MockFilterConfig
import org.springframework.test.context.junit.jupiter.SpringExtension
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.RequestBuilder
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder
import org.springframework.transaction.annotation.Transactional

/** USER_* checks carry the project/organization being acted on (token backend). */
@ExtendWith(SpringExtension::class)
@SpringBootTest(classes = [ManagementPortalTestApp::class])
internal class UserResourceScopeIntTest(
    @Autowired private val userResource: UserResource,
    @Autowired private val userRepository: UserRepository,
    @Autowired private val projectRepository: ProjectRepository,
    @Autowired private val roleService: RoleService,
    @Autowired private val passwordService: PasswordService,
    @Autowired private val jacksonMessageConverter: MappingJackson2HttpMessageConverter,
    @Autowired private val pageableArgumentResolver: PageableHandlerMethodArgumentResolver,
    @Autowired private val exceptionTranslator: ExceptionTranslator,
) {
    private fun project(name: String): Project = projectRepository.findOneWithEagerRelationshipsByName(name)!!

    private val a get() = project("radar")
    private val b get() = project("Radar-Pilot-01")

    /** A MockMvc whose caller [login] holds ROLE_PROJECT_ADMIN on [projects] (token roles come from this user). */
    private fun callerMvc(login: String, vararg projects: Project, authority: String = "ROLE_PROJECT_ADMIN"): MockMvc {
        val caller = User()
        caller.id = 99L
        caller.setLogin(login)
        caller.activated = true
        caller.roles = projects.map { Role(Authority(authority), it) }.toMutableSet()
        val filter = OAuthHelper.createAuthenticationFilter(caller)
        filter.init(MockFilterConfig())
        return MockMvcBuilders.standaloneSetup(userResource).setCustomArgumentResolvers(pageableArgumentResolver)
            .setControllerAdvice(exceptionTranslator).setMessageConverters(jacksonMessageConverter)
            .addFilter<StandaloneMockMvcBuilder>(filter)
            .defaultRequest<StandaloneMockMvcBuilder>(get("/").with(OAuthHelper.bearerToken(login, "x:$authority")))
            .build()
    }

    private fun perform(request: RequestBuilder, mvc: MockMvc): ResultActions {
        val result = mvc.perform(request)
        val mvcResult = result.andReturn()
        return if (mvcResult.request.isAsyncStarted) mvc.perform(asyncDispatch(mvcResult)) else result
    }

    private fun savedUser(login: String, vararg roles: Role): User {
        val user = User()
        user.setLogin(login)
        user.password = passwordService.generateEncodedPassword()
        user.activated = true
        user.email = "$login@example.org"
        user.langKey = "en"
        user.roles = roles.toMutableSet()
        return userRepository.saveAndFlush(user)
    }

    private fun adminOf(p: Project): Role = roleService.getProjectRole(RoleAuthority.PROJECT_ADMIN, p.id!!)

    private fun roleDto(p: Project?, authority: RoleAuthority = RoleAuthority.PROJECT_ADMIN) = RoleDTO().also {
        it.authorityName = authority.authority
        it.projectId = p?.id
    }

    private fun vm(login: String, vararg roles: RoleDTO) = ManagedUserVM().also {
        it.login = login
        it.password = "Password1!x"
        it.firstName = "First"
        it.lastName = "Last"
        it.isActivated = true
        it.email = "$login@example.org"
        it.langKey = "en"
        it.roles = roles.toSet()
    }

    private fun json(o: Any) = TestUtil.convertObjectToJsonBytes(o)

    private fun create(mvc: MockMvc, body: ManagedUserVM) =
        perform(post("/api/users").contentType(TestUtil.APPLICATION_JSON_UTF8).content(json(body)), mvc)

    @Test
    @Transactional
    fun project_admin_creates_user_with_role_in_own_project() {
        create(callerMvc("pa-a", a), vm("scope-new-a", roleDto(a))).andExpect(status().isCreated)
        assertThat(userRepository.findOneByLogin("scope-new-a")).isNotNull
    }

    @Test
    @Transactional
    fun project_admin_cannot_assign_role_in_other_project() {
        create(callerMvc("pa-a", a), vm("scope-new-b", roleDto(b))).andExpect(status().isForbidden)
        create(callerMvc("pa-a", a), vm("scope-new-ab", roleDto(a), roleDto(b))).andExpect(status().isForbidden)
        assertThat(userRepository.findOneByLogin("scope-new-b")).isNull()
        assertThat(userRepository.findOneByLogin("scope-new-ab")).isNull()
    }

    @Test
    @Transactional
    fun project_admin_cannot_create_global_or_roleless_user() {
        create(callerMvc("pa-a", a), vm("scope-roleless")).andExpect(status().isForbidden)
        create(callerMvc("pa-a", a), vm("scope-sys", roleDto(null, RoleAuthority.SYS_ADMIN))).andExpect(status().isForbidden)
        assertThat(userRepository.findOneByLogin("scope-roleless")).isNull()
    }

    @Test
    @Transactional
    fun sys_admin_creates_global_user() {
        val mvc = MockMvcBuilders.standaloneSetup(userResource).setControllerAdvice(exceptionTranslator)
            .setMessageConverters(jacksonMessageConverter)
            .addFilter<StandaloneMockMvcBuilder>(OAuthHelper.createAuthenticationFilter().also { it.init(MockFilterConfig()) })
            .defaultRequest<StandaloneMockMvcBuilder>(get("/").with(OAuthHelper.bearerToken())).build()
        create(mvc, vm("scope-sys-ok", roleDto(null, RoleAuthority.SYS_ADMIN))).andExpect(status().isCreated)
    }

    @Test
    @Transactional
    fun project_admin_reads_and_deletes_only_users_of_own_project() {
        savedUser("scope-in-a", adminOf(a))
        savedUser("scope-in-b", adminOf(b))
        savedUser("scope-in-ab", adminOf(a), adminOf(b))
        savedUser("scope-no-roles")
        val mvc = callerMvc("pa-a", a)
        perform(get("/api/users/scope-in-a"), mvc).andExpect(status().isOk)
        perform(get("/api/users/scope-in-ab"), mvc).andExpect(status().isOk) // any one scope suffices
        perform(get("/api/users/scope-in-b"), mvc).andExpect(status().isForbidden)
        perform(get("/api/users/scope-no-roles"), mvc).andExpect(status().isForbidden)
        perform(get("/api/users/scope-unknown"), mvc).andExpect(status().isForbidden)
        perform(delete("/api/users/scope-in-b"), mvc).andExpect(status().isForbidden)
        assertThat(userRepository.findOneByLogin("scope-in-b")).isNotNull
        perform(delete("/api/users/scope-in-a"), mvc).andExpect(status().isOk)
        assertThat(userRepository.findOneByLogin("scope-in-a")).isNull()
    }

    @Test
    @Transactional
    fun caller_reads_own_user_whatever_its_stored_roles() {
        savedUser("scope-self", adminOf(b))
        perform(get("/api/users/scope-self"), callerMvc("scope-self", a)).andExpect(status().isOk)
    }

    @Test
    @Transactional
    fun update_checks_stored_user_not_body_login() {
        val inA = savedUser("scope-upd-a", adminOf(a))
        val inB = savedUser("scope-upd-b", adminOf(b))
        val mvc = callerMvc("pa-a", a)
        // body names A's user, id is B's user
        val spoof = vm("scope-upd-a", roleDto(b)).also { it.id = inB.id }
        perform(put("/api/users").contentType(TestUtil.APPLICATION_JSON_UTF8).content(json(spoof)), mvc)
            .andExpect(status().isForbidden)
        // moving A's user into B needs B's scope too, and removing A's role needs A's
        val move = vm("scope-upd-a", roleDto(b)).also { it.id = inA.id }
        perform(put("/api/users").contentType(TestUtil.APPLICATION_JSON_UTF8).content(json(move)), mvc)
            .andExpect(status().isForbidden)
        val keep = vm("scope-upd-a", roleDto(a)).also { it.id = inA.id; it.email = "scope-upd-a-new@example.org" }
        perform(put("/api/users").contentType(TestUtil.APPLICATION_JSON_UTF8).content(json(keep)), mvc)
            .andExpect(status().isOk)
        assertThat(userRepository.findOneByLogin("scope-upd-b")!!.roles.map { it.project?.projectName })
            .containsExactly(b.projectName)
    }

    @Test
    @Transactional
    fun user_list_not_scope_filtered_known_gap() {
        // known gap, ruling R115: list needs the USER_READ scope only; per-scope filtering is a follow-up
        savedUser("scope-list-b", adminOf(b))
        perform(get("/api/users?login=scope-list-b"), callerMvc("pa-a", a)).andExpect(status().isOk)
    }

    private fun putRoles(mvc: MockMvc, login: String, vararg roles: RoleDTO) =
        perform(put("/api/users/$login/roles").contentType(TestUtil.APPLICATION_JSON_UTF8).content(json(roles.toSet())), mvc)

    @Test
    @Transactional
    fun owner_cannot_self_promote_through_roles_endpoint(): Unit = runBlocking {
        val owner = savedUser("scope-owner", roleService.getProjectRole(RoleAuthority.PROJECT_OWNER, a.id!!))
        putRoles(callerMvc("scope-owner", a, authority = "ROLE_PROJECT_OWNER"), "scope-owner", roleDto(a))
            .andExpect(status().isForbidden)
        assertThat(userRepository.findOneWithRolesByLogin("scope-owner")!!.roles.map { it.authority?.name })
            .containsExactly("ROLE_PROJECT_OWNER")
        assertThat(owner.id).isNotNull
    }

    @Test
    @Transactional
    fun roles_endpoint_is_scoped_to_target_user(): Unit = runBlocking {
        savedUser("scope-roles-b", adminOf(b))
        savedUser("scope-roles-a", adminOf(a))
        val mvc = callerMvc("pa-a", a)
        perform(get("/api/users/scope-roles-b/roles"), mvc).andExpect(status().isForbidden)
        putRoles(mvc, "scope-roles-b", roleDto(a)).andExpect(status().isForbidden)
        perform(get("/api/users/scope-roles-a/roles"), mvc).andExpect(status().isOk)
        putRoles(mvc, "scope-roles-a", roleDto(a, RoleAuthority.PROJECT_OWNER)).andExpect(status().isNoContent)
    }

    @Test
    @Transactional
    fun scope_denials_are_generic_and_malformed_roles_are_400(): Unit = runBlocking {
        val mvc = callerMvc("pa-caller-x", a)
        val body = create(mvc, vm("scope-gen", roleDto(b))).andExpect(status().isForbidden).andReturn().response.contentAsString
        assertThat(body).doesNotContain(b.projectName).doesNotContain("pa-caller-x")
        create(mvc, vm("scope-gen2", roleDto(null))).andExpect(status().isBadRequest)
        val unknown = RoleDTO().also { it.authorityName = "ROLE_PROJECT_ADMIN"; it.projectId = 987654L }
        create(mvc, vm("scope-gen3", unknown)).andExpect(status().isForbidden)
    }

    private fun orgCallerMvc(login: String, org: Organization): MockMvc {
        val caller = User()
        caller.id = 99L
        caller.setLogin(login)
        caller.activated = true
        caller.roles = mutableSetOf(Role(Authority("ROLE_ORGANIZATION_ADMIN")).also { r -> r.organization = org })
        val filter = OAuthHelper.createAuthenticationFilter(caller)
        filter.init(MockFilterConfig())
        return MockMvcBuilders.standaloneSetup(userResource).setCustomArgumentResolvers(pageableArgumentResolver)
            .setControllerAdvice(exceptionTranslator).setMessageConverters(jacksonMessageConverter)
            .addFilter<StandaloneMockMvcBuilder>(filter)
            .defaultRequest<StandaloneMockMvcBuilder>(get("/").with(OAuthHelper.bearerToken(login, "${org.name}:ROLE_ORGANIZATION_ADMIN")))
            .build()
    }

    private fun orgAdminDto(org: Organization) = RoleDTO().also {
        it.authorityName = RoleAuthority.ORGANIZATION_ADMIN.authority
        it.organizationId = org.id
    }

    @Test
    @Transactional
    fun project_admin_cannot_create_or_grant_organization_admin_but_organization_admin_can() {
        val org = a.organization!!
        val pa = callerMvc("pa-a", a)
        create(pa, vm("scope-org-new", orgAdminDto(org))).andExpect(status().isForbidden)
        assertThat(userRepository.findOneByLogin("scope-org-new")).isNull()
        savedUser("scope-org-target", adminOf(a))
        putRoles(pa, "scope-org-target", roleDto(a), orgAdminDto(org)).andExpect(status().isForbidden)
        assertThat(userRepository.findOneWithRolesByLogin("scope-org-target")!!.roles.map { it.authority?.name })
            .containsExactly("ROLE_PROJECT_ADMIN")

        val oa = orgCallerMvc("oa-a", org)
        putRoles(oa, "scope-org-target", roleDto(a), orgAdminDto(org)).andExpect(status().isNoContent)
    }
}
