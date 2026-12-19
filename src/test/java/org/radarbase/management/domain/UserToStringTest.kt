package org.radarbase.management.domain

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class UserToStringTest {
    @Test
    fun to_string_carries_the_id_only() {
        val user = User().apply {
            id = 7L
            setLogin("a-login")
            firstName = "Jane"
            lastName = "Doe"
            email = "jane@example.org"
            activationKey = "secret-key"
        }
        assertThat(user.toString()).isEqualTo("User{id=7}")
    }
}
