package org.radarbase.management.domain

import liquibase.Contexts
import liquibase.Liquibase
import liquibase.database.DatabaseFactory
import liquibase.database.jvm.JdbcConnection
import liquibase.resource.ClassLoaderResourceAccessor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.radarbase.management.domain.enumeration.ProjectStatus
import org.radarbase.management.service.dto.ProjectDTO
import org.radarbase.management.service.dto.acceptsEnrolment
import java.sql.DriverManager

class ProjectStatusTest {
    @Test
    fun only_ongoing_or_null_accepts_enrolment() {
        assertTrue(Project().apply { projectStatus = null }.acceptsEnrolment())
        assertTrue(Project().apply { projectStatus = ProjectStatus.ONGOING }.acceptsEnrolment())
        assertTrue(ProjectDTO().apply { projectStatus = null }.acceptsEnrolment())
        assertTrue(ProjectDTO().apply { projectStatus = ProjectStatus.ONGOING }.acceptsEnrolment())
        listOf(
            ProjectStatus.PLANNING, ProjectStatus.FOLLOW_UP, ProjectStatus.ENDED, ProjectStatus.ARCHIVED,
        ).forEach { s ->
            assertFalse(Project().apply { projectStatus = s }.acceptsEnrolment(), "$s")
            assertFalse(ProjectDTO().apply { projectStatus = s }.acceptsEnrolment(), "$s")
        }
    }

    @Test
    fun migration_moves_planning_and_null_to_ongoing() {
        DriverManager.getConnection("jdbc:hsqldb:mem:projectStatusMigration", "sa", "").use { c ->
            c.createStatement().use { st ->
                st.execute("create table project (id bigint primary key, project_status varchar(255))")
                st.execute("insert into project values (1, 'PLANNING'), (2, null), (3, 'ENDED'), (4, 'ONGOING')")
            }
            val db = DatabaseFactory.getInstance()
                .findCorrectDatabaseImplementation(JdbcConnection(c))
            Liquibase(
                "config/liquibase/changelog/20261216120000_project_status_lifecycle.xml",
                ClassLoaderResourceAccessor(), db,
            ).update(Contexts())
            val statuses = c.createStatement().use { st ->
                st.executeQuery("select id, project_status from project order by id").use { rs ->
                    buildList { while (rs.next()) add(rs.getString(2)) }
                }
            }
            assertEquals(listOf("ONGOING", "ONGOING", "ENDED", "ONGOING"), statuses)
        }
    }
}
