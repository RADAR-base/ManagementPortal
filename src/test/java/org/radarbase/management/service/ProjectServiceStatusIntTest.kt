package org.radarbase.management.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.radarbase.management.ManagementPortalTestApp
import org.radarbase.management.domain.enumeration.ProjectStatus
import org.radarbase.management.service.dto.ProjectDTO
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.junit.jupiter.SpringExtension
import org.springframework.transaction.annotation.Transactional

@ExtendWith(SpringExtension::class)
@SpringBootTest(classes = [ManagementPortalTestApp::class])
@Transactional
class ProjectServiceStatusIntTest(@Autowired private val projectService: ProjectService) {
    private fun dto(status: ProjectStatus?) = ProjectDTO().apply {
        projectName = "status-test-${status ?: "null"}"
        description = "d"
        location = "l"
        projectStatus = status
    }

    @Test
    fun new_project_defaults_to_ongoing() {
        assertEquals(ProjectStatus.ONGOING, projectService.save(dto(null)).projectStatus)
    }

    @Test
    fun explicit_status_is_kept() {
        assertEquals(ProjectStatus.ARCHIVED, projectService.save(dto(ProjectStatus.ARCHIVED)).projectStatus)
    }
}
