package org.radarbase.management.keto

import org.hamcrest.Matchers.greaterThanOrEqualTo
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.radarbase.auth.authorization.RoleAuthority
import org.radarbase.auth.keto.KetoContainer
import org.radarbase.auth.keto.KetoReadClient
import org.radarbase.auth.keto.KetoWriteClient
import org.radarbase.management.ManagementPortalTestApp
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.security.test.context.support.WithMockUser
import org.springframework.test.context.junit.jupiter.SpringExtension
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.context.WebApplicationContext

@ExtendWith(SpringExtension::class)
@SpringBootTest(classes = [ManagementPortalTestApp::class, KetoResyncResourceIntTest.Config::class])
class KetoResyncResourceIntTest(@Autowired private val context: WebApplicationContext) {
    private lateinit var mvc: MockMvc

    @TestConfiguration
    class Config {
        @Bean
        fun ketoRelay(queue: KetoSyncQueueRepository, loader: KetoFactsLoader, tm: PlatformTransactionManager) =
            KetoRelay(queue, loader, KetoReadClient(keto.readUrl), KetoWriteClient(keto.writeUrl), TransactionTemplate(tm), skipLocked = false)
    }

    @BeforeEach
    fun setup() {
        mvc = webAppContextSetup(context).build() // no filter chain: the method security on the endpoint is what is under test
    }

    @Test
    @WithMockUser(authorities = [RoleAuthority.SYS_ADMIN_AUTHORITY])
    fun sys_admin_gets_changed_and_failed_counts() {
        mvc.perform(post("/api/admin/keto/resync"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.changed").value(greaterThanOrEqualTo(0)))
            .andExpect(jsonPath("$.failed").value(0))
    }

    @Test
    @WithMockUser(authorities = ["ROLE_USER"])
    fun non_admin_is_forbidden() {
        mvc.perform(post("/api/admin/keto/resync")).andExpect(status().isForbidden)
    }

    companion object {
        val keto = KetoContainer().also { it.start() }

        @JvmStatic
        @AfterAll
        fun stop() = keto.stop()
    }
}
