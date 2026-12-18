package org.radarbase.auth.keto

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

internal class KetoTupleProjectorTest {
    @Test
    fun moved_subject_keeps_old_project_as_former() {
        val t = KetoTupleProjector.tuples(SubjectFacts("s1", projects = setOf("p-old", "p-new"), activeProject = "p-new"))
        assertEquals(
            setOf(
                RelationTuple(KetoObject("Subject", "s1"), "former_projects", subjectSet = SubjectSet("Project", "p-old")),
                RelationTuple(KetoObject("Subject", "s1"), "project", subjectSet = SubjectSet("Project", "p-new")),
                RelationTuple(KetoObject("Subject", "s1"), "self", subjectId = "s1"),
            ),
            t,
        )
    }

    @Test
    fun inactive_subject_has_no_self_and_no_active_project() {
        val t = KetoTupleProjector.tuples(SubjectFacts("s1", projects = setOf("p"), activeProject = null))
        assertEquals(
            setOf(RelationTuple(KetoObject("Subject", "s1"), "former_projects", subjectSet = SubjectSet("Project", "p"))),
            t,
        )
    }

    @Test
    fun removed_subject_keeps_its_project_but_has_no_self() {
        val t = KetoTupleProjector.tuples(SubjectFacts("s1", setOf("p"), "p", removed = true))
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
                RelationTuple(KetoObject("Source", "id:uuid-1"), "subject", subjectSet = SubjectSet("Subject", "s1")),
                RelationTuple(KetoObject("Source", "name:phone-1"), "subject", subjectSet = SubjectSet("Subject", "s1")),
            ),
            t,
        )
        assertEquals(KetoObject("Source", "id:uuid-1"), KetoObject.sourceById("uuid-1"))
        assertEquals(KetoObject("Source", "name:phone-1"), KetoObject.sourceByName("phone-1"))
    }

    @Test
    fun source_named_like_another_sources_id_stays_in_name_space() {
        // mallory renames her source to the victim's source id
        val t = KetoTupleProjector.tuples(SourceFacts("uuid-mallory", "uuid-victim", "mallory", null))
        assertEquals(
            setOf(KetoObject.sourceById("uuid-mallory"), KetoObject.sourceByName("uuid-victim")),
            t.map { it.obj }.toSet(),
        )
        val victim = KetoTupleProjector.tuples(SourceFacts("uuid-victim", "phone-v", "victim", null))
        assertTrue(t.none { m -> victim.any { it.obj == m.obj } })
    }

    @Test
    fun source_with_same_id_and_name_has_two_objects() {
        val t = KetoTupleProjector.tuples(SourceFacts("x", "x", "s1", null))
        assertEquals(setOf(KetoObject.sourceById("x"), KetoObject.sourceByName("x")), t.map { it.obj }.toSet())
    }

    @Test
    fun unassigned_source_links_project() {
        val t = KetoTupleProjector.tuples(SourceFacts("uuid-1", "phone-1", null, "p"))
        assertEquals(
            setOf(
                RelationTuple(KetoObject("Source", "id:uuid-1"), "project", subjectSet = SubjectSet("Project", "p")),
                RelationTuple(KetoObject("Source", "name:phone-1"), "project", subjectSet = SubjectSet("Project", "p")),
            ),
            t,
        )
    }

    @Test
    fun source_with_subject_follows_the_subject_only() {
        val t = KetoTupleProjector.tuples(SourceFacts("uuid-1", "phone-1", "s1", "p"))
        assertEquals(setOf("subject"), t.map { it.relation }.toSet())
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
                RelationTuple(p, "platform", subjectSet = SubjectSet("Platform", "radar")),
            ),
            t,
        )
    }

    @Test
    fun project_links_its_organization() {
        val t = KetoTupleProjector.tuples(ProjectFacts("p", "o", emptySet(), emptySet(), emptySet(), emptySet()))
        assertEquals(
            setOf(
                RelationTuple(KetoObject("Project", "p"), "organization", subjectSet = SubjectSet("Organization", "o")),
                RelationTuple(KetoObject("Project", "p"), "platform", subjectSet = SubjectSet("Platform", "radar")),
            ),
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

    @Test
    fun awkward_names_pass_through_unchanged() {
        for (name in listOf("with space", "O'Brien", "a@b.example", "ünï-日本語-😀", "x#1", "a:b:c")) {
            assertEquals(
                setOf(
                    RelationTuple(KetoObject("Project", name), "organization", subjectSet = SubjectSet("Organization", name)),
                    RelationTuple(KetoObject("Project", name), "admins", subjectId = name),
                    RelationTuple(KetoObject("Project", name), "platform", subjectSet = SubjectSet("Platform", "radar")),
                ),
                KetoTupleProjector.tuples(ProjectFacts(name, name, setOf(name), emptySet(), emptySet(), emptySet())),
            )
            assertEquals(
                setOf(KetoObject.sourceById(name), KetoObject.sourceByName(name)),
                KetoTupleProjector.tuples(SourceFacts(name, name, name, null)).map { it.obj }.toSet(),
            )
        }
    }

    @Test
    fun blank_ids_are_rejected() {
        assertThrows<IllegalArgumentException> { KetoTupleProjector.tuples(PlatformFacts(setOf(" "))) }
        assertThrows<IllegalArgumentException> { KetoTupleProjector.tuples(OrganizationFacts("", emptySet(), emptySet())) }
        assertThrows<IllegalArgumentException> { KetoTupleProjector.tuples(OrganizationFacts("o", emptySet(), setOf(""))) }
        assertThrows<IllegalArgumentException> { KetoTupleProjector.tuples(ProjectFacts("p", " ", emptySet(), emptySet(), emptySet(), emptySet())) }
        assertThrows<IllegalArgumentException> { KetoTupleProjector.tuples(SubjectFacts("s", setOf("p"), "")) }
        assertThrows<IllegalArgumentException> { KetoTupleProjector.tuples(SourceFacts("uuid", "", "s", null)) }
        assertThrows<IllegalArgumentException> { KetoTupleProjector.tuples(SourceFacts("uuid", "n", null, "")) }
        assertThrows<IllegalArgumentException> { KetoTupleProjector.tuples(UserFacts("\t", emptySet(), emptySet())) }
    }

    @Test
    fun relation_tuple_needs_exactly_one_subject() {
        assertThrows<IllegalArgumentException> { RelationTuple(KetoObject.PLATFORM, "sys_admins") }
        assertThrows<IllegalArgumentException> {
            RelationTuple(KetoObject.PLATFORM, "sys_admins", subjectId = "a", subjectSet = SubjectSet("User", "a"))
        }
    }
}
