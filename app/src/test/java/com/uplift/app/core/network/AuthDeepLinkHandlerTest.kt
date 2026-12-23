package com.uplift.app.core.network

import android.net.Uri
import com.uplift.app.core.config.AppConfig
import com.uplift.app.domain.model.AppError
import com.uplift.app.domain.model.AuthDeepLinkResult
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AuthDeepLinkHandlerTest {

    private fun fakeUri(
        scheme: String? = "uplift",
        host: String? = "auth-callback",
        params: Map<String, String> = emptyMap(),
    ): Uri {
        val uri = mockk<Uri>(relaxed = true)
        every { uri.scheme } returns scheme
        every { uri.host } returns host
        every { uri.getQueryParameter(any()) } answers { params[firstArg()] }
        return uri
    }

    @Test
    fun signupCallback_exchangesCodeAndEmitsEmailVerified() = runTest {
        var exchangedCode: String? = null
        val handler = AuthDeepLinkHandler(
            appConfig = AppConfig(),
            codeExchanger = { code -> exchangedCode = code },
        )

        val result = handler.handleUri(
            fakeUri(params = mapOf("flow" to "signup", "code" to "pkce-123")),
        )

        assertEquals("pkce-123", exchangedCode)
        assertEquals(AuthDeepLinkResult.EmailVerified, result)
    }

    @Test
    fun recoveryCallback_exchangesCodeAndEmitsPasswordRecoveryReady() = runTest {
        var exchangedCode: String? = null
        val handler = AuthDeepLinkHandler(
            appConfig = AppConfig(),
            codeExchanger = { code -> exchangedCode = code },
        )

        val result = handler.handleUri(
            fakeUri(params = mapOf("flow" to "recovery", "code" to "rec-456")),
        )

        assertEquals("rec-456", exchangedCode)
        assertEquals(AuthDeepLinkResult.PasswordRecoveryReady, result)
    }

    @Test
    fun errorParameter_emitsDeepLinkInvalidOrExpiredWithoutExchanging() = runTest {
        var called = false
        val handler = AuthDeepLinkHandler(
            appConfig = AppConfig(),
            codeExchanger = { called = true },
        )

        val result = handler.handleUri(
            fakeUri(params = mapOf("error" to "access_denied", "error_code" to "otp_expired")),
        )

        assertEquals(AuthDeepLinkResult.Error(AppError.DeepLinkInvalidOrExpired), result)
        assertEquals(false, called)
    }

    @Test
    fun duplicateCallback_isIgnored() = runTest {
        var count = 0
        val handler = AuthDeepLinkHandler(
            appConfig = AppConfig(),
            codeExchanger = { count++ },
        )
        val uri = fakeUri(params = mapOf("flow" to "signup", "code" to "same-code"))

        val first = handler.handleUri(uri)
        val second = handler.handleUri(uri)

        assertEquals(AuthDeepLinkResult.EmailVerified, first)
        assertNull(second)
        assertEquals(1, count)
    }

    @Test
    fun networkFailureDuringExchange_mapsToNetworkUnavailable() = runTest {
        val handler = AuthDeepLinkHandler(
            appConfig = AppConfig(),
            codeExchanger = { throw IOException("offline") },
        )

        val result = handler.handleUri(
            fakeUri(params = mapOf("flow" to "signup", "code" to "net-fail")),
        )

        assertTrue(result is AuthDeepLinkResult.Error)
        assertEquals(AppError.NetworkUnavailable, (result as AuthDeepLinkResult.Error).error)
    }

    @Test
    fun unrelatedScheme_returnsNull() = runTest {
        val handler = AuthDeepLinkHandler(
            appConfig = AppConfig(),
            codeExchanger = {},
        )

        val result = handler.handleUri(
            fakeUri(scheme = "https", host = "example.com", params = mapOf("code" to "abc")),
        )

        assertNull(result)
    }
}
