package org.radarbase.auth.keto

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.radarbase.auth.authorization.Permission
import org.radarbase.auth.authorization.RoleAuthority

internal class KetoOplGeneratorTest {
    private val opl = KetoOplGenerator.generate()

    @Test
    fun committed_opl_matches_generator() {
        val committed = javaClass.getResource("/keto/radar.opl.ts")!!.readText()
        assertEquals(opl, committed, "run ./gradlew :radar-auth:generateKetoOpl")
    }

    @Test
    fun every_permission_has_a_permit() {
        Permission.values().forEach { assertTrue(opl.contains("${it.name}: (ctx: Context)"), it.name) }
    }

    @Test
    fun every_namespace_defines_every_permit() {
        val classes = opl.split("\nclass ").drop(1)
        assertEquals(listOf("User", "Platform", "Organization", "Project", "Subject", "Source"), classes.map { it.substringBefore(' ') })
        classes.forEach { body ->
            Permission.values().forEach { assertTrue(body.contains("    ${it.name}: (ctx: Context)"), "${body.substringBefore(' ')} ${it.name}") }
        }
    }

    @Test
    fun user_permits_do_not_grant_any_user() {
        assertFalse(opl.contains("_any"))
    }

    @Test
    fun sys_admin_reaches_projects_only_through_platform() {
        assertEquals(
            "this.related.sys_admins.includes(ctx.subject)",
            permit("Platform", Permission.AUDIT_READ),
        )
        assertFalse(opl.substringAfter("class Organization").substringBefore("\nclass ").contains("sys_admins"))
        // AUDIT_READ is SYS_ADMIN only: a project admits it through its platform link alone
        assertEquals(PLATFORM_TERM, permit("Project", Permission.AUDIT_READ))
        assertEquals("this.related.nobody.includes(ctx.subject)", permit("Organization", Permission.AUDIT_READ))
        assertFalse(opl.contains("!"))
    }

    @Test
    fun every_project_permit_admits_sys_admins_through_platform() {
        assertTrue(opl.contains("class Project implements Namespace {\n  related: {\n    platform: Platform[]\n"))
        Permission.values().forEach { assertTrue(permit("Project", it).endsWith(PLATFORM_TERM), it.name) }
    }

    @Test
    fun participant_reaches_subject_and_source_only() {
        assertEquals(
            "this.related.self.includes(ctx.subject) ||\n" +
                "      this.related.project.traverse((p) => p.permits.MEASUREMENT_READ(ctx)) ||\n" +
                "      this.related.former_projects.traverse((p) => p.permits.MEASUREMENT_READ(ctx))",
            permit("Subject", Permission.MEASUREMENT_READ),
        )
        assertEquals(
            "this.related.subject.traverse((s) => s.permits.MEASUREMENT_READ(ctx)) ||\n" +
                "      this.related.project.traverse((p) => p.permits.MEASUREMENT_READ(ctx))",
            permit("Source", Permission.MEASUREMENT_READ),
        )
        assertFalse(permit("Project", Permission.MEASUREMENT_READ).contains("self"))
    }

    @Test
    fun project_permit_lists_granted_roles() {
        // PROJECT_UPDATE: org admin and project admin/owner, not affiliate or analyst
        assertEquals(
            "this.related.admins.includes(ctx.subject) ||\n" +
                "      this.related.owners.includes(ctx.subject) ||\n" +
                "      this.related.organization.traverse((o) => o.related.admins.includes(ctx.subject)) ||\n" +
                "      $PLATFORM_TERM",
            permit("Project", Permission.PROJECT_UPDATE),
        )
    }

    @Test
    fun user_permits_follow_the_target_users_orgs_and_projects() {
        assertEquals(
            "this.related.organizations.traverse((o) => o.related.admins.includes(ctx.subject)) ||\n" +
                "      this.related.projects.traverse((p) => p.permits.USER_UPDATE(ctx))",
            permit("User", Permission.USER_UPDATE),
        )
    }

    @Test
    fun former_projects_only_grant_reads() {
        Permission.values().forEach { p ->
            val staffReach = permit("Project", p) != "this.related.nobody.includes(ctx.subject)"
            assertEquals(staffReach && p.operation == Permission.Operation.READ, permit("Subject", p).contains("former_projects"), p.name)
        }
        assertEquals(
            "this.related.self.includes(ctx.subject) ||\n" +
                "      this.related.project.traverse((p) => p.permits.MEASUREMENT_CREATE(ctx))",
            permit("Subject", Permission.MEASUREMENT_CREATE),
        )
    }

    @Test
    fun project_roles_reach_an_organization_only_for_organization_permissions() {
        assertEquals(
            "this.related.projects.traverse((p) => p.related.admins.includes(ctx.subject)) ||\n" +
                "      this.related.projects.traverse((p) => p.related.owners.includes(ctx.subject)) ||\n" +
                "      this.related.projects.traverse((p) => p.related.affiliates.includes(ctx.subject)) ||\n" +
                "      this.related.projects.traverse((p) => p.related.analysts.includes(ctx.subject)) ||\n" +
                "      this.related.admins.includes(ctx.subject)",
            permit("Organization", Permission.ORGANIZATION_READ),
        )
        listOf(Permission.PROJECT_UPDATE, Permission.PROJECT_DELETE, Permission.PROJECT_READ, Permission.SUBJECT_DELETE, Permission.SOURCE_CREATE)
            .forEach { assertEquals("this.related.admins.includes(ctx.subject)", permit("Organization", it), it.name) }
    }

    @Test
    fun custom_matrix_drives_the_permits() {
        val custom = KetoOplGenerator.generate(
            mapOf(Permission.PROJECT_DELETE to setOf(RoleAuthority.PROJECT_ANALYST, RoleAuthority.SYS_ADMIN)),
        )
        assertEquals("this.related.analysts.includes(ctx.subject) ||\n      $PLATFORM_TERM", permit("Project", Permission.PROJECT_DELETE, custom))
        assertEquals("this.related.sys_admins.includes(ctx.subject)", permit("Platform", Permission.PROJECT_DELETE, custom))
        assertEquals("this.related.nobody.includes(ctx.subject)", permit("Project", Permission.PROJECT_READ, custom))
        assertEquals("this.related.nobody.includes(ctx.subject)", permit("Platform", Permission.PROJECT_READ, custom))
    }

    @Test
    fun granting_inactive_participant_fails() {
        assertThrows<IllegalStateException> {
            KetoOplGenerator.generate(mapOf(Permission.SUBJECT_READ to setOf(RoleAuthority.INACTIVE_PARTICIPANT)))
        }
    }

    @Test
    fun every_namespace_has_a_nobody_relation() {
        assertEquals(6, Regex("\n    nobody: User\\[\\]\n").findAll(opl).count())
    }

    private companion object {
        const val PLATFORM_TERM = "this.related.platform.traverse((p) => p.related.sys_admins.includes(ctx.subject))"
    }

    private fun permit(namespace: String, permission: Permission, text: String = opl): String = text
        .substringAfter("\nclass $namespace ")
        .substringAfter("    ${permission.name}: (ctx: Context): boolean =>\n      ")
        .substringBefore(",\n")
}
