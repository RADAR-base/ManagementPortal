package org.radarbase.auth.authorization

/** Service to determine the relationship between entities. */
interface EntityRelationService {
    /**
     * From a [project] name, return an organization name.
     * @return organization name if found, null otherwise.
     */
    suspend fun findOrganizationOfProject(project: String): String?

    /** Whether given [organization] name has a [project] with given name. */
    suspend fun organizationContainsProject(organization: String, project: String): Boolean =
        findOrganizationOfProject(project) == organization

    /** Every project name: the candidates a Keto-backed oracle checks when listing referents. */
    suspend fun projectNames(): Collection<String> = emptyList()

    /** Every organization name: the candidates a Keto-backed oracle checks when listing referents. */
    suspend fun organizationNames(): Collection<String> = emptyList()
}
