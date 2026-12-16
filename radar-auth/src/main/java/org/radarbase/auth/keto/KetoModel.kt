package org.radarbase.auth.keto

/** Keto namespace names; each matches a class in the generated `keto/radar.opl.ts`. */
object Ns {
    const val PLATFORM = "Platform"
    const val ORGANIZATION = "Organization"
    const val PROJECT = "Project"
    const val SUBJECT = "Subject"
    const val SOURCE = "Source"
    const val USER = "User"
}

/** A Keto object: [namespace] plus the MP name of the entity as [id]. */
data class KetoObject(val namespace: String, val id: String) {
    companion object {
        /** The single object holding global roles. */
        val PLATFORM = KetoObject(Ns.PLATFORM, "radar")
    }
}

/** A Keto subject set; [relation] `null` points at the object itself, as used by `traverse`. */
data class SubjectSet(val namespace: String, val id: String, val relation: String? = null)

/** A Keto relation tuple `obj#relation@subject`, with exactly one of [subjectId] and [subjectSet]. */
data class RelationTuple(
    val obj: KetoObject,
    val relation: String,
    val subjectId: String? = null,
    val subjectSet: SubjectSet? = null,
) {
    init {
        require((subjectId == null) != (subjectSet == null)) {
            "Relation tuple needs exactly one of subjectId and subjectSet"
        }
    }
}
