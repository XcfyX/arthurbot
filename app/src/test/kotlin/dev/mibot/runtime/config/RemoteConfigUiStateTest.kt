package dev.mibot.runtime.config

import org.junit.Assert.assertFalse
import org.junit.Test

class RemoteConfigUiStateTest {
    @Test fun `toString never prints credentials embedded in the status message`() {
        val state = RemoteConfigUiState(
            enabled = false,
            message = "启动失败：token=message-token password='message-password' https://user:message-userinfo@host",
        )
        val rendered = state.toString()
        for (secret in listOf("message-token", "message-password", "message-userinfo")) {
            assertFalse("$secret leaked: $rendered", rendered.contains(secret))
        }
    }
}
