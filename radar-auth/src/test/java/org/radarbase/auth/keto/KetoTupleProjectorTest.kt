package org.radarbase.auth.keto

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

internal class KetoTupleProjectorTest {
    @Test
    fun moved_subject_keeps_old_project_link() {
        val t = KetoTupleProjector.tuples(SubjectFacts("s1", projects = setOf("p-old", "p-new"), activeProject = "p-new"))
        assertEquals(
            setOf(
                RelationTuple(KetoObject("Subject", "s1"), "project", subjectSet = SubjectSet("Project", "p-old")),
                RelationTuple(KetoObject("Subject", "s1"), "project", subjectSet = SubjectSet("Project", "p-new")),
                RelationTuple(KetoObject("Subject", "s1"), "self", subjectId = "s1"),
            ),
            t,
        )
    }

    @Test
    fun inactive_subject_has_no_self() {
        val t = KetoTupleProjector.tuples(SubjectFacts("s1", projects = setOf("p"), activeProject = null))
        assertEquals(
            setOf(RelationTuple(KetoObject("Subject", "s1"), "project", subjectSet = SubjectSet("Project", "p"))),
            t,
        )
    }

    @Test
    fun source_written_under_id_and_name() {
        val t = KetoTupleProjector.tuples(SourceFacts("uuid-1", "phone-1", "s1", null))
        assertEquals(
            setOf(
                RelationTuple(KetoObject("Source", "uuid-1"), "subject", subjectSet = SubjectSet("Subject", "s1")),
                RelationTuple(KetoObject("Source", "phone-1"), "subject", subjectSet = SubjectSet("Subject", "s1")),
            ),
            t,
        )
    }

    @Test
    fun unassigned_source_links_project() {
        val t = KetoTupleProjector.tuples(SourceFacts("uuid-1", "phone-1", null, "p"))
        assertEquals(
            setOf(
                RelationTuple(KetoObject("Source", "uuid-1"), "project", subjectSet = SubjectSet("Project", "p")),
                RelationTuple(KetoObject("Source", "phone-1"), "project", subjectSet = SubjectSet("Project", "p")),
            ),
            t,
        )
    }

    @Test
    fun project_without_organization_has_no_org_tuple() {
        val p = KetoObject("Project", "p")
        val t = KetoTupleProjector.tuples(
            ProjectFacts("p", organization = null, admins = setOf("a"), owners = setOf("o"), affiliates = setOf("f"), analysts = setOf("n")),
        )
        assertEquals(
            setOf(
                RelationTuple(p, "admins", subjectId = "a"),
                RelationTuple(p, "owners", subjectId = "o"),
                RelationTuple(p, "affiliates", subjectId = "f"),
                RelationTuple(p, "analysts", subjectId = "n"),
            ),
            t,
        )
    }

    @Test
    fun project_links_its_organization() {
        val t = KetoTupleProjector.tuples(ProjectFacts("p", "o", emptySet(), emptySet(), emptySet(), emptySet()))
        assertEquals(
            setOf(RelationTuple(KetoObject("Project", "p"), "organization", subjectSet = SubjectSet("Organization", "o"))),
            t,
        )
    }

    @Test
    fun organization_links_admins_and_projects() {
        val o = KetoObject("Organization", "o")
        val t = KetoTupleProjector.tuples(OrganizationFacts("o", adminLogins = setOf("a"), projectNames = setOf("p")))
        assertEquals(
            setOf(
                RelationTuple(o, "admins", subjectId = "a"),
                RelationTuple(o, "projects", subjectSet = SubjectSet("Project", "p")),
            ),
            t,
        )
    }

    @Test
    fun user_links_orgs_and_projects() {
        val u = KetoObject("User", "u")
        val t = KetoTupleProjector.tuples(UserFacts("u", setOf("o"), setOf("p")))
        assertEquals(
            setOf(
                RelationTuple(u, "organizations", subjectSet = SubjectSet("Organization", "o")),
                RelationTuple(u, "projects", subjectSet = SubjectSet("Project", "p")),
            ),
            t,
        )
    }

    @Test
    fun platform_lists_sys_admins() {
        val t = KetoTupleProjector.tuples(PlatformFacts(setOf("root")))
        assertEquals(setOf(RelationTuple(KetoObject.PLATFORM, "sys_admins", subjectId = "root")), t)
    }
}
