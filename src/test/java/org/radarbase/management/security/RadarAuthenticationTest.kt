package org.radarbase.management.security

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.radarbase.auth.token.RadarToken

internal class RadarAuthenticationTest {
    private fun auth(
        user: String? = null,
        sub: String? = null,
        client: String? = null,
        clientCredentials: Boolean = false,
    ): RadarAuthentication {
        val token = mock<RadarToken>()
        whenever(token.roles).thenReturn(emptySet())
        whenever(token.username).thenReturn(user)
        whenever(token.subject).thenReturn(sub)
        whenever(token.clientId).thenReturn(client)
        whenever(token.isClientCredentials).thenReturn(clientCredentials)
        return RadarAuthentication(token)
    }

    @Test
    fun user_name_wins_over_sub() {
        assertThat(auth(user = "u", sub = "s").name).isEqualTo("u")
    }

    @Test
    fun falls_back_to_sub_without_user_name() {
        assertThat(auth(sub = "s").name).isEqualTo("s")
        assertThat(auth(user = " ", sub = "s").name).isEqualTo("s")
    }

    @Test
    fun client_credentials_use_client_id() {
        assertThat(auth(client = "c", clientCredentials = true).name).isEqualTo("c")
    }

    @Test
    fun blank_or_missing_name_fails_closed() {
        assertThatThrownBy { auth().name }.isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { auth(user = "", sub = " ").name }.isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { auth(client = "", clientCredentials = true).name }
            .isInstanceOf(IllegalStateException::class.java)
    }
}
