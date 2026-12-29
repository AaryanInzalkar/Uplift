package com.uplift.app.core.notifications

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ConditionalFirebaseTokenProviderTest {

    private class FakeFirebaseClient(
        var configured: Boolean,
        var onFetch: suspend () -> String = { "live_firebase_token_abc" },
        var onDelete: suspend () -> Unit = {},
    ) : FirebaseMessagingClient {
        val events = mutableListOf<String>()
        override fun isConfigured(): Boolean = configured
        override suspend fun fetchToken(): String {
            events += "fetch"
            return onFetch()
        }

        override suspend fun deleteToken() {
            events += "delete"
            onDelete()
        }
    }

    private class FakeMockProvider : FcmTokenProvider {
        var getCalls = 0
        var rotateCalls = 0
        override suspend fun getToken(): String {
            getCalls++
            return "mock_token_dev"
        }

        override suspend fun rotateToken(): String {
            rotateCalls++
            return "mock_token_rotated"
        }
    }

    @Test
    fun unconfiguredDebug_fallsBackToMockProvider() = runTest {
        val mock = FakeMockProvider()
        val provider = ConditionalFirebaseTokenProvider(
            firebaseClient = FakeFirebaseClient(configured = false),
            mockProvider = mock,
            isDebugBuild = true,
        )
        assertEquals("mock_token_dev", provider.getToken())
        assertEquals("mock_token_rotated", provider.rotateToken())
        assertEquals(1, mock.getCalls)
        assertEquals(1, mock.rotateCalls)
    }

    @Test
    fun unconfiguredRelease_failsClosedWithoutCallingMock() = runTest {
        val mock = FakeMockProvider()
        val provider = ConditionalFirebaseTokenProvider(
            firebaseClient = FakeFirebaseClient(configured = false),
            mockProvider = mock,
            isDebugBuild = false,
        )
        try {
            provider.getToken()
            fail("Expected FirebaseMessagingNotConfiguredException")
        } catch (_: FirebaseMessagingNotConfiguredException) {
            // expected
        }
        try {
            provider.rotateToken()
            fail("Expected FirebaseMessagingNotConfiguredException")
        } catch (_: FirebaseMessagingNotConfiguredException) {
            // expected
        }
        assertEquals(0, mock.getCalls)
        assertEquals(0, mock.rotateCalls)
    }

    @Test
    fun configuredSuccess_returnsValidatedTokenAndRotatesInOrder() = runTest {
        val mock = FakeMockProvider()
        val client = FakeFirebaseClient(
            configured = true,
            onFetch = { "  live_tok_12345  " },
        )
        val provider = ConditionalFirebaseTokenProvider(
            firebaseClient = client,
            mockProvider = mock,
            isDebugBuild = false,
        )
        assertEquals("live_tok_12345", provider.getToken())
        assertEquals("live_tok_12345", provider.rotateToken())
        assertEquals(listOf("fetch", "delete", "fetch"), client.events)
        assertEquals(0, mock.getCalls)
        assertEquals(0, mock.rotateCalls)
    }

    @Test
    fun configuredFailure_neverFallsBackToMockInDebugOrRelease() = runTest {
        for (isDebug in listOf(true, false)) {
            val mock = FakeMockProvider()
            val client = FakeFirebaseClient(
                configured = true,
                onFetch = { throw IllegalStateException("SERVICE_NOT_AVAILABLE") },
            )
            val provider = ConditionalFirebaseTokenProvider(client, mock, isDebug)
            try {
                provider.getToken()
                fail("Expected FcmTokenUnavailableException for isDebug=$isDebug")
            } catch (_: FcmTokenUnavailableException) {
                // expected
            }
            assertEquals(0, mock.getCalls)
            assertEquals(0, mock.rotateCalls)

            val deleteFailClient = FakeFirebaseClient(
                configured = true,
                onDelete = { throw IllegalStateException("DELETE_FAILED") },
            )
            val rotateProvider = ConditionalFirebaseTokenProvider(deleteFailClient, mock, isDebug)
            try {
                rotateProvider.rotateToken()
                fail("Expected FcmTokenUnavailableException on delete failure for isDebug=$isDebug")
            } catch (_: FcmTokenUnavailableException) {
                // expected
            }
            assertEquals(0, mock.rotateCalls)
            assertEquals(listOf("delete"), deleteFailClient.events)
        }
    }

    @Test
    fun configuredInvalidToken_rejectsWithoutLeakingRawValue() = runTest {
        val secret = "super_secret_bad token_value"
        val samples = listOf("", "   ", secret, "a".repeat(513))
        for (sample in samples) {
            val mock = FakeMockProvider()
            val provider = ConditionalFirebaseTokenProvider(
                firebaseClient = FakeFirebaseClient(configured = true, onFetch = { sample }),
                mockProvider = mock,
                isDebugBuild = true,
            )
            try {
                provider.getToken()
                fail("Expected invalid token rejection")
            } catch (e: FcmTokenUnavailableException) {
                assertFalse(e.message.orEmpty().contains("super_secret"))
                assertFalse(e.message.orEmpty().contains("aaaa"))
            }
            assertEquals(0, mock.getCalls)
        }
    }

    @Test
    fun cancellationAndFatalError_propagateUnswallowed() = runTest {
        val cancelProvider = ConditionalFirebaseTokenProvider(
            firebaseClient = FakeFirebaseClient(
                configured = true,
                onFetch = { throw CancellationException("cancelled") },
            ),
            mockProvider = FakeMockProvider(),
            isDebugBuild = true,
        )
        var gotCancel = false
        try {
            cancelProvider.getToken()
        } catch (_: CancellationException) {
            gotCancel = true
        }
        assertTrue(gotCancel)

        val errProvider = ConditionalFirebaseTokenProvider(
            firebaseClient = FakeFirebaseClient(
                configured = true,
                onFetch = { throw AssertionError("fatal_oom_probe") },
            ),
            mockProvider = FakeMockProvider(),
            isDebugBuild = true,
        )
        try {
            errProvider.getToken()
            fail("Fatal Error must propagate")
        } catch (err: AssertionError) {
            assertEquals("fatal_oom_probe", err.message)
        }
    }
}
