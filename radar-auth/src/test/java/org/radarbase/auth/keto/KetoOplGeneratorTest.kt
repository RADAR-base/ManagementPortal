package org.radarbase.auth.keto

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.radarbase.auth.authorization.Permission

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
    fun sys_admin_only_through_platform() {
        assertEquals(
            "this.related.sys_admins.includes(ctx.subject)",
            permit("Platform", Permission.AUDIT_READ),
        )
        assertFalse(opl.substringAfter("class Organization").contains("sys_admins"))
        // nobody but SYS_ADMIN may read audits, so entity namespaces always deny it
        assertEquals(
            "this.related.project.includes(ctx.subject) && !this.related.project.includes(ctx.subject)",
            permit("Subject", Permission.AUDIT_READ),
        )
    }

    @Test
    fun participant_reaches_subject_and_source_only() {
        assertEquals(
            "this.related.self.includes(ctx.subject) ||\n" +
                "      this.related.project.traverse((p) => p.permits.MEASUREMENT_READ(ctx))",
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
                "      this.related.organization.traverse((o) => o.related.admins.includes(ctx.subject))",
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

    private fun permit(namespace: String, permission: Permission): String = opl
        .substringAfter("\nclass $namespace ")
        .substringAfter("    ${permission.name}: (ctx: Context): boolean =>\n      ")
        .substringBefore(",\n")
}
